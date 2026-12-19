package io.github.tbeimu.gongxiaozhu.network

import io.github.tbeimu.gongxiaozhu.data.AccountDraft
import io.github.tbeimu.gongxiaozhu.data.NetworkMode
import io.github.tbeimu.gongxiaozhu.data.VaultUnavailableException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

enum class LoginTaskOutcome { SUCCESS, FAILED, TIMED_OUT, CANCELLED, NEEDS_CHOICE }

internal const val WIFI_READY_WAIT_MS = 2_500L
internal const val CONFIG_STABLE_DEBOUNCE_MS = 350L

data class LoginUiState(
    val running: Boolean = false,
    val message: String = "连接校园 WiFi 后，可使用默认账号登录",
    val wifiConnected: Boolean = false,
    val mode: NetworkMode? = null,
    val needsChoice: Boolean = false,
    val completed: Boolean = false,
    val taskId: String? = null,
    val diagnostics: List<LoginDiagnostic> = emptyList(),
    val outcome: LoginTaskOutcome? = null,
    val wifiSnapshotKnown: Boolean = false,
    val failureReason: LoginFailureReason? = null,
    val diagnosticSummary: LoginDiagnosticSummary = LoginDiagnosticSummary(),
)

/** Main-thread state machine. The service owns execution, never an Activity or ViewModel. */
class CampusLoginController(
    private val scope: CoroutineScope,
    private val authenticator: CampusAuthenticator,
    private val credentials: suspend (String?) -> AccountDraft?,
    private val startService: (String) -> Unit,
    private val storageFailure: () -> Unit,
    private val monotonicClock: MonotonicClock = SystemMonotonicClock,
    private val wifiReadyWaitMs: Long = WIFI_READY_WAIT_MS,
    private val configStableDebounceMs: Long = CONFIG_STABLE_DEBOUNCE_MS,
    private val onMobileDataObservationChanged: (Boolean) -> Unit = {},
) {
    private val mutable = MutableStateFlow(LoginUiState())
    val state = mutable.asStateFlow()
    private val wifiFlow = MutableStateFlow<WifiConnection?>(null)
    private var foreground = false
    private var attempted = false
    private var unseenResult = false
    private var ready = false
    private var automatic = false
    private var mode = NetworkMode.AUTO
    private var accountId: String? = null
    private var wifi: WifiConnection? = null
    private var hasWifiSnapshot = false
    private var job: Job? = null
    private var attempt: Attempt? = null
    private var serviceOwner: String? = null
    private var wifiReadyJob: Job? = null
    private var latestMobileDataState: MobileDataState = MobileDataState.Unknown
    private var retryGeneration = 0L
    private var retryContext: MobileDataRetryContext? = null
    private var observingMobileData = false

    private data class MobileDataRetryContext(
        val generation: Long,
        val wifiKey: String,
        val ipv4Identity: String?,
        val accountId: String?,
        val mode: NetworkMode,
        val taskId: String,
        val baseline: MobileDataState,
        val retryEligible: Boolean,
        val retryPending: Boolean = false,
        val retryConsumed: Boolean = false,
        val failureReason: LoginFailureReason? = null,
    )

    private class Attempt(val id: String, val wifi: WifiConnection, val accountId: String?, val mode: NetworkMode,
        val deadline: CampusLoginDeadline, val isMobileDataRetry: Boolean = false) {
        val started = CompletableDeferred<Unit>()
        var latestWifi: WifiConnection = wifi
        var cancelled = false
        var deadlineReached = false
        var cancelMessage = "认证已取消；已建立的网络连接不会退出"
        var cancelReason: LoginFailureReason = LoginFailureReason.CANCELLED
        var confirmedResult: LoginResult? = null
        var recoveryUsed = false
        var controlledRecoveryAttempted = false
        var credentialsSubmitted = false
        var configUpdatedOnly = false
        var wifiReadyWaitMs = 0L
    }

    fun awaitWifiSnapshot() { hasWifiSnapshot = false }
    fun awaitAccountReadiness() { ready = false }

    fun isAuthenticatedOn(networkKey: String): Boolean = hasWifiSnapshot && wifi?.key == networkKey && state.value.completed

    fun enterForeground() {
        if (foreground) return
        foreground = true
        attempted = attempt != null || unseenResult
        unseenResult = false
        syncMobileDataObservation()
        if (!evaluatePendingMobileDataRetry()) maybeAutomatic()
    }

    fun foregroundFocusResumed() {
        if (!foreground) return
        syncMobileDataObservation()
        evaluatePendingMobileDataRetry()
    }

    fun leaveForeground() {
        foreground = false
        cancelWifiReadyWait()
        syncMobileDataObservation()
    }

    fun configure(ready: Boolean, automatic: Boolean, mode: NetworkMode, accountId: String?) {
        val modeChanged = this.mode != mode
        val accountChanged = this.accountId != accountId
        if (modeChanged || !ready) cancel(message = "设置或账号状态发生变化，已停止认证，请手动重试")
        if (modeChanged) clearRetryContext("mode_changed")
        if (!ready) clearRetryContext("storage_unavailable")
        if (!automatic) clearRetryContext("auto_login_disabled")
        if (accountChanged) clearRetryContext("default_account_changed")
        this.ready = ready
        this.automatic = automatic
        this.mode = mode
        this.accountId = accountId
        if (!ready || !automatic) cancelWifiReadyWait()
        syncMobileDataObservation()
        if (!evaluatePendingMobileDataRetry()) maybeAutomatic()
    }

    fun mobileDataChanged(next: MobileDataState) {
        latestMobileDataState = next
        val ctx = retryContext
        if (ctx != null && ctx.retryEligible && !ctx.retryConsumed) {
            when (classifyMobileDataTransition(ctx.baseline, next)) {
                MobileDataTransition.BASELINE -> {
                    retryContext = ctx.copy(baseline = next)
                }
                MobileDataTransition.SUBSCRIPTION_CHANGED -> {
                    retryContext = ctx.copy(baseline = next, retryPending = false)
                }
                MobileDataTransition.TURNED_OFF -> {
                    retryContext = ctx.copy(baseline = next, retryPending = true)
                    mutable.value = state.value.copy(diagnosticSummary = buildDiagnosticSummary(
                        mobileDataOffDetected = true,
                    ))
                    evaluatePendingMobileDataRetry()
                }
                MobileDataTransition.TURNED_ON -> {
                    retryContext = ctx.copy(baseline = next, retryPending = false)
                    mutable.value = state.value.copy(diagnosticSummary = buildDiagnosticSummary(
                        retryRejectedReason = if (ctx.retryPending) "mobile_data_reenabled" else state.value.diagnosticSummary.retryRejectedReason,
                    ))
                }
                MobileDataTransition.NONE -> Unit
            }
        } else {
            mutable.value = state.value.copy(diagnosticSummary = buildDiagnosticSummary())
        }
    }

    fun wifiChanged(connection: WifiConnection?) {
        val firstSnapshot = !hasWifiSnapshot
        val previous = wifi
        val change = classifyWifiChange(previous, connection)
        hasWifiSnapshot = true
        wifi = connection
        wifiFlow.value = connection
        when (change) {
            WifiChangeKind.DISCONNECTED -> {
                cancelWifiReadyWait()
                clearRetryContext("wifi_disconnected")
                val message = "未连接 WiFi，请先连接校园 WiFi"
                if (attempt != null) {
                    cancel(message = message, reason = LoginFailureReason.WIFI_CHANGED)
                    mutable.value = state.value.copy(wifiConnected = false, wifiSnapshotKnown = true,
                        diagnosticSummary = buildDiagnosticSummary(wifiIdentityChanged = true))
                } else {
                    mutable.value = LoginUiState(message = message, wifiConnected = false, wifiSnapshotKnown = true,
                        diagnosticSummary = buildDiagnosticSummary(wifiIdentityChanged = true))
                }
            }
            WifiChangeKind.IDENTITY_CHANGED -> {
                cancelWifiReadyWait()
                val currentAttempt = attempt
                val switchedAttempt = currentAttempt != null && currentAttempt.wifi.key != connection?.key
                if (retryContext != null && retryContext?.wifiKey != connection?.key) {
                    clearRetryContext("wifi_switched")
                }
                val message = if (connection?.ipv4Ready == false) "正在连接…" else "WiFi 已变化，请检查认证状态"
                if (switchedAttempt) {
                    cancel(message = "WiFi 已变化，请检查认证状态", reason = LoginFailureReason.WIFI_CHANGED)
                    mutable.value = state.value.copy(wifiConnected = true, wifiSnapshotKnown = true,
                        diagnosticSummary = buildDiagnosticSummary(wifiIdentityChanged = true))
                } else if (currentAttempt != null && connection != null) {
                    currentAttempt.latestWifi = connection
                    mutable.value = state.value.copy(wifiConnected = true, wifiSnapshotKnown = true,
                        diagnosticSummary = buildDiagnosticSummary())
                } else if (previous != null || state.value.taskId == null) {
                    mutable.value = LoginUiState(message = message, wifiConnected = true, wifiSnapshotKnown = true,
                        diagnosticSummary = buildDiagnosticSummary(wifiIdentityChanged = previous != null))
                } else {
                    mutable.value = state.value.copy(wifiConnected = true, wifiSnapshotKnown = true,
                        diagnosticSummary = buildDiagnosticSummary())
                }
            }
            WifiChangeKind.CRITICAL_IPV4_CHANGED -> {
                cancelWifiReadyWait()
                clearRetryContext("ipv4_changed")
                if (attempt != null) {
                    cancel(message = "WiFi 地址已变化，请重新检查认证状态", reason = LoginFailureReason.WIFI_CHANGED)
                    mutable.value = state.value.copy(wifiConnected = true, wifiSnapshotKnown = true,
                        diagnosticSummary = buildDiagnosticSummary(wifiIdentityChanged = true))
                } else {
                    mutable.value = state.value.copy(wifiConnected = true, wifiSnapshotKnown = true,
                        diagnosticSummary = buildDiagnosticSummary(wifiIdentityChanged = true))
                }
            }
            WifiChangeKind.BECAME_READY -> {
                cancelWifiReadyWait()
                if (connection != null) {
                    attempt?.latestWifi = connection
                    retryContext?.let { ctx ->
                        if (ctx.wifiKey == connection.key && ctx.ipv4Identity == null && connection.ipv4Identity != null) {
                            retryContext = ctx.copy(ipv4Identity = connection.ipv4Identity)
                        }
                    }
                }
                mutable.value = state.value.copy(wifiConnected = true, wifiSnapshotKnown = true,
                    diagnosticSummary = buildDiagnosticSummary())
            }
            WifiChangeKind.CONFIG_ONLY -> {
                if (connection != null) {
                    attempt?.let { active ->
                        active.latestWifi = connection
                        active.configUpdatedOnly = true
                    }
                }
                mutable.value = state.value.copy(wifiConnected = true, wifiSnapshotKnown = true,
                    diagnosticSummary = buildDiagnosticSummary(configUpdatedOnly = true))
            }
            WifiChangeKind.UNCHANGED -> {
                if (firstSnapshot) {
                    val currentAttempt = attempt
                    if (currentAttempt != null && currentAttempt.wifi.key != connection?.key) {
                        val message = if (connection == null) "未连接 WiFi，请先连接校园 WiFi" else "WiFi 已变化，请检查认证状态"
                        cancel(message = message, reason = LoginFailureReason.WIFI_CHANGED)
                        clearRetryContext("wifi_changed_on_resume")
                        mutable.value = state.value.copy(wifiConnected = connection != null, wifiSnapshotKnown = true,
                            diagnosticSummary = buildDiagnosticSummary(wifiIdentityChanged = true))
                    } else if (currentAttempt != null) {
                        if (connection != null) currentAttempt.latestWifi = connection
                        mutable.value = state.value.copy(wifiConnected = connection != null, wifiSnapshotKnown = true,
                            diagnosticSummary = buildDiagnosticSummary())
                    } else if (state.value.taskId == null) {
                        val message = if (connection == null) "未连接 WiFi，请先连接校园 WiFi" else "WiFi 已变化，请检查认证状态"
                        mutable.value = LoginUiState(message = message, wifiConnected = connection != null, wifiSnapshotKnown = true,
                            diagnosticSummary = buildDiagnosticSummary())
                    } else {
                        mutable.value = state.value.copy(wifiConnected = connection != null, wifiSnapshotKnown = true,
                            diagnosticSummary = buildDiagnosticSummary())
                    }
                }
            }
        }
        syncMobileDataObservation()
        if (!evaluatePendingMobileDataRetry()) maybeAutomatic()
    }

    private fun maybeAutomatic() {
        if (!foreground || !ready || !hasWifiSnapshot || attempted || job != null || serviceOwner != null) return
        val currentWifi = wifi
        if (automatic && currentWifi != null && !currentWifi.ipv4Ready) {
            scheduleWifiReadyWait(currentWifi.key) {
                if (foreground && ready && automatic && !attempted && job == null && serviceOwner == null &&
                    wifi?.key == currentWifi.key) {
                    startLogin(isMobileDataRetry = false)
                }
            }
            return
        }
        cancelWifiReadyWait()
        attempted = true
        if (automatic && currentWifi != null) startLogin(isMobileDataRetry = false)
    }

    fun login() {
        startLogin(isMobileDataRetry = false)
    }

    private fun startLogin(isMobileDataRetry: Boolean) {
        if (!foreground || !ready || !hasWifiSnapshot || job != null || serviceOwner != null) return
        cancelWifiReadyWait()
        attempted = true
        val selected = wifi ?: run {
            mutable.value = LoginUiState(message = "未连接 WiFi，请先连接校园 WiFi", wifiSnapshotKnown = true,
                diagnosticSummary = buildDiagnosticSummary())
            return
        }
        val current = Attempt(UUID.randomUUID().toString(), selected, accountId, mode,
            CampusLoginDeadline.start(monotonicClock), isMobileDataRetry = isMobileDataRetry)
        attempt = current
        if (!isMobileDataRetry) {
            val generation = ++retryGeneration
            retryContext = MobileDataRetryContext(
                generation = generation,
                wifiKey = selected.key,
                ipv4Identity = selected.ipv4Identity,
                accountId = current.accountId,
                mode = current.mode,
                taskId = current.id,
                baseline = latestMobileDataState,
                retryEligible = automatic && current.accountId != null,
            )
        }
        val initialMessage = if (isMobileDataRetry) "已关闭移动数据，正在重新连接…" else "正在启动认证，可切换到后台…"
        mutable.value = LoginUiState(
            running = true,
            message = initialMessage,
            wifiConnected = true,
            mode = current.mode,
            taskId = current.id,
            diagnostics = if (isMobileDataRetry) listOf(LoginDiagnostic(LoginStep.MOBILE_DATA_RETRY, 0L, LoginStepResult.RESPONSE)) else emptyList(),
            wifiSnapshotKnown = true,
            diagnosticSummary = buildDiagnosticSummary(retryTriggered = isMobileDataRetry),
        )
        syncMobileDataObservation()
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val taskBudget = current.deadline.remainingTaskMillis()
                if (taskBudget == 0L) {
                    expire(current)
                    return@launch
                }
                withTimeout(taskBudget) {
                    current.started.await()
                    if (!current.latestWifi.ipv4Ready) {
                        val waitStart = monotonicClock.nowMillis()
                        val waitBudget = current.deadline.remainingWorkMillis(wifiReadyWaitMs)
                        if (waitBudget > 0L) {
                            if (owns(current) && current.confirmedResult == null && state.value.outcome == null) {
                                mutable.value = state.value.copy(message = "正在连接…")
                            }
                            withTimeoutOrNull(waitBudget) {
                                wifiFlow.first { candidate ->
                                    candidate == null || candidate.key != current.wifi.key || candidate.ipv4Ready
                                }
                            }
                        }
                        val waited = (monotonicClock.nowMillis() - waitStart).coerceAtLeast(0L)
                        current.wifiReadyWaitMs = waited
                        recordDiagnostic(
                            current,
                            LoginDiagnostic(
                                LoginStep.WIFI_READY,
                                waited,
                                if (current.latestWifi.ipv4Ready) LoginStepResult.RESPONSE else LoginStepResult.UNCONFIRMED,
                            ),
                        )
                        if (!owns(current)) return@withTimeout
                        if (current.deadline.workExpired()) {
                            publishResult(current, LoginResult(PortalProblem.TIMED_OUT.hint, mode = current.mode,
                                problem = PortalProblem.TIMED_OUT, failureReason = LoginFailureReason.TIMED_OUT))
                            return@withTimeout
                        }
                    }
                    val transport = DiagnosticPortalTransport(current.latestWifi.transport) { diagnostic ->
                        recordDiagnostic(current, diagnostic)
                    }
                    val progress = object : LoginProgress {
                        override fun invoke(message: String) {
                            scope.launch {
                                if (owns(current) && current.confirmedResult == null && state.value.outcome == null) {
                                    mutable.value = state.value.copy(message = message)
                                }
                            }
                        }
                        override fun deadline(): CampusLoginDeadline = current.deadline
                        override fun modeIdentified(mode: NetworkMode) {
                            scope.launch {
                                if (owns(current) && state.value.outcome == null) {
                                    mutable.value = state.value.copy(mode = mode)
                                }
                            }
                        }
                        override fun confirmed(result: LoginResult) {
                            if (!result.completed || result.needsChoice) return
                            scope.launch {
                                if (owns(current) && current.confirmedResult == null) publishResult(current, result)
                            }
                        }
                        override fun credentialsSubmitting() {
                            scope.launch {
                                if (owns(current)) {
                                    current.credentialsSubmitted = true
                                    mutable.value = state.value.copy(diagnosticSummary = buildDiagnosticSummary())
                                }
                            }
                        }
                        override suspend fun recoverTransport(): PortalTransport? {
                            if (current.recoveryUsed || current.credentialsSubmitted || !owns(current)) return null
                            val latest = current.latestWifi
                            if (latest.transportFactory == null && latest === current.wifi) return null
                            current.recoveryUsed = true
                            val startedAt = monotonicClock.nowMillis()
                            val waitBudget = current.deadline.remainingWorkMillis(configStableDebounceMs)
                            if (waitBudget > 0L) delay(minOf(configStableDebounceMs, waitBudget))
                            if (!owns(current) || current.deadline.workExpired()) {
                                recordDiagnostic(current, LoginDiagnostic(
                                    LoginStep.NETWORK_RECOVERY,
                                    (monotonicClock.nowMillis() - startedAt).coerceAtLeast(0L),
                                    LoginStepResult.CANCELLED,
                                ))
                                return null
                            }
                            val refreshedWifi = current.latestWifi
                            if (refreshedWifi.key != current.wifi.key) return null
                            current.controlledRecoveryAttempted = true
                            val fresh = refreshedWifi.createFreshTransport()
                            recordDiagnostic(current, LoginDiagnostic(
                                LoginStep.NETWORK_RECOVERY,
                                (monotonicClock.nowMillis() - startedAt).coerceAtLeast(0L),
                                LoginStepResult.RESPONSE,
                            ))
                            return DiagnosticPortalTransport(fresh) { diagnostic ->
                                recordDiagnostic(current, diagnostic)
                            }
                        }
                    }
                    val result = authenticator.login(transport, current.mode, { credentials(current.accountId) }, progress)
                    publishResult(current, result)
                }
            } catch (_: TimeoutCancellationException) {
                expire(current)
            } catch (error: CancellationException) {
                if (attempt === current && !current.deadlineReached) mutable.value = state.value.copy(message = current.cancelMessage,
                    completed = false, needsChoice = false, outcome = LoginTaskOutcome.CANCELLED,
                    failureReason = current.cancelReason, diagnosticSummary = buildDiagnosticSummary())
                throw error
            } catch (_: VaultUnavailableException) {
                storageFailure()
                publishResult(current, LoginResult("账号存储不可用，认证已停止",
                    failureReason = LoginFailureReason.STORAGE_UNAVAILABLE))
            } catch (_: Exception) {
                publishResult(current, LoginResult("认证未完成，请检查网络和默认账号后手动重试",
                    failureReason = LoginFailureReason.CONNECTION))
            }
        }.also { task -> task.invokeOnCompletion {
            scope.launch {
                // Also runs when cancellation happens before the coroutine body first executes.
                if (attempt === current) {
                    attempt = null
                    job = null
                    unseenResult = !foreground
                    mutable.value = state.value.copy(running = false, wifiConnected = wifi != null,
                        message = if (current.cancelled) current.cancelMessage else state.value.message,
                        diagnosticSummary = buildDiagnosticSummary())
                    syncMobileDataObservation()
                    evaluatePendingMobileDataRetry()
                }
            }
        } }
        job?.start()
        try { startService(current.id) }
        catch (_: Exception) { cancel(current.id, "无法启动认证服务，请回到 App 后手动重试") }
    }

    private fun recordDiagnostic(current: Attempt, diagnostic: LoginDiagnostic) {
        scope.launch {
            if (attempt === current && !current.cancelled) {
                mutable.value = state.value.copy(
                    diagnostics = (state.value.diagnostics + diagnostic).takeLast(24),
                    diagnosticSummary = buildDiagnosticSummary(),
                )
            }
        }
    }

    private fun scheduleWifiReadyWait(wifiKey: String, onTimeout: () -> Unit) {
        if (wifiReadyJob?.isActive == true) return
        mutable.value = state.value.copy(message = "正在连接…", wifiConnected = true, wifiSnapshotKnown = true,
            diagnosticSummary = buildDiagnosticSummary())
        wifiReadyJob = scope.launch {
            delay(wifiReadyWaitMs)
            wifiReadyJob = null
            if (wifi?.key == wifiKey) onTimeout()
        }
    }

    private fun cancelWifiReadyWait() {
        wifiReadyJob?.cancel()
        wifiReadyJob = null
    }

    private fun owns(current: Attempt): Boolean = attempt === current && !current.cancelled && !current.deadlineReached &&
        wifi?.key == current.wifi.key && state.value.taskId == current.id

    private fun publishResult(current: Attempt, result: LoginResult) {
        if (!owns(current)) return
        val accepted = current.confirmedResult ?: result
        if (accepted.completed && !accepted.needsChoice) current.confirmedResult = accepted
        val resolvedReason = if (accepted.completed) null else accepted.failureReason ?: when {
            accepted.needsChoice -> LoginFailureReason.NEEDS_CHOICE
            accepted.problem != null -> accepted.problem.toFailureReason()
            else -> LoginFailureReason.CONNECTION
        }
        updateRetryContextAfterResult(current, accepted, resolvedReason)
        mutable.value = state.value.copy(message = accepted.message, mode = accepted.mode,
            needsChoice = accepted.needsChoice, completed = accepted.completed,
            outcome = when {
                accepted.completed -> LoginTaskOutcome.SUCCESS
                accepted.needsChoice -> LoginTaskOutcome.NEEDS_CHOICE
                accepted.problem == PortalProblem.TIMED_OUT -> LoginTaskOutcome.TIMED_OUT
                else -> LoginTaskOutcome.FAILED
            },
            failureReason = resolvedReason,
            diagnosticSummary = buildDiagnosticSummary())
        syncMobileDataObservation()
    }

    private fun updateRetryContextAfterResult(current: Attempt, accepted: LoginResult, reason: LoginFailureReason?) {
        val ctx = retryContext ?: return
        if (ctx.taskId != current.id) return
        if (accepted.completed) {
            clearRetryContext("auth_succeeded")
            return
        }
        if (current.isMobileDataRetry || ctx.retryConsumed) {
            retryContext = ctx.copy(retryEligible = false, retryPending = false, retryConsumed = true, failureReason = reason)
            return
        }
        if (reason != null && reason.retryableOnMobileDataOff) {
            retryContext = ctx.copy(failureReason = reason, retryEligible = automatic && accountId != null)
        } else {
            clearRetryContext("non_retryable_${reason?.name?.lowercase() ?: "unknown"}")
        }
    }

    private fun evaluatePendingMobileDataRetry(): Boolean {
        val ctx = retryContext ?: return false
        if (!ctx.retryEligible || !ctx.retryPending || ctx.retryConsumed) return false
        val reason = ctx.failureReason ?: return false
        if (!reason.retryableOnMobileDataOff) {
            clearRetryContext("non_retryable")
            return false
        }
        if (!foreground || !ready || !automatic || !hasWifiSnapshot) return false
        if (job != null || attempt != null || serviceOwner != null) return false
        val currentWifi = wifi ?: run {
            clearRetryContext("wifi_disconnected")
            return false
        }
        if (currentWifi.key != ctx.wifiKey) {
            clearRetryContext("wifi_switched")
            return false
        }
        if (ctx.ipv4Identity != null && currentWifi.ipv4Identity != null && currentWifi.ipv4Identity != ctx.ipv4Identity) {
            clearRetryContext("ipv4_changed")
            return false
        }
        if (accountId == null || accountId != ctx.accountId || mode != ctx.mode) {
            clearRetryContext("context_changed")
            return false
        }
        val mobileState = latestMobileDataState
        if (mobileState !is MobileDataState.Known || mobileState.enabled) {
            retryContext = ctx.copy(retryPending = false)
            return false
        }
        if (!currentWifi.ipv4Ready) {
            scheduleWifiReadyWait(currentWifi.key) { evaluatePendingMobileDataRetry() }
            return true
        }
        retryContext = ctx.copy(retryEligible = false, retryPending = false, retryConsumed = true)
        syncMobileDataObservation()
        startLogin(isMobileDataRetry = true)
        return true
    }

    private fun clearRetryContext(reason: String) {
        val hadContext = retryContext != null
        retryContext = null
        syncMobileDataObservation()
        if (hadContext) {
            mutable.value = state.value.copy(diagnosticSummary = buildDiagnosticSummary(retryRejectedReason = reason))
        }
    }

    private fun syncMobileDataObservation() {
        val ctx = retryContext
        val needed = foreground && ready && automatic && wifi != null &&
            ctx != null && ctx.retryEligible && !ctx.retryConsumed &&
            (attempt != null || ctx.failureReason?.retryableOnMobileDataOff == true)
        if (observingMobileData != needed) {
            observingMobileData = needed
            onMobileDataObservationChanged(needed)
        }
    }

    private fun buildDiagnosticSummary(
        wifiIdentityChanged: Boolean = false,
        configUpdatedOnly: Boolean = false,
        mobileDataOffDetected: Boolean = false,
        retryTriggered: Boolean = false,
        retryRejectedReason: String? = null,
    ): LoginDiagnosticSummary {
        val previous = state.value.diagnosticSummary
        val currentWifi = attempt?.latestWifi ?: wifi
        val ctx = retryContext
        return LoginDiagnosticSummary(
            physicalWifiBound = currentWifi != null,
            defaultNetwork = currentWifi?.defaultNetwork ?: DefaultNetworkType.UNKNOWN,
            mobileDataKnown = latestMobileDataState is MobileDataState.Known,
            wifiIpv4Ready = currentWifi?.ipv4Ready == true,
            wifiDnsBound = currentWifi != null,
            wifiIdentityChanged = wifiIdentityChanged,
            configUpdatedOnly = configUpdatedOnly || attempt?.configUpdatedOnly == true,
            wifiReadyWaitMs = attempt?.wifiReadyWaitMs ?: previous.wifiReadyWaitMs,
            controlledRecoveryAttempted = attempt?.controlledRecoveryAttempted == true || previous.controlledRecoveryAttempted,
            credentialsSubmitted = attempt?.credentialsSubmitted == true,
            failureReason = ctx?.failureReason ?: state.value.failureReason,
            mobileDataOffDetected = mobileDataOffDetected || ctx?.retryPending == true || previous.mobileDataOffDetected,
            retryEligible = ctx?.retryEligible == true && !ctx.retryConsumed,
            retryTriggered = retryTriggered || attempt?.isMobileDataRetry == true || previous.retryTriggered,
            retryRejectedReason = retryRejectedReason ?: previous.retryRejectedReason,
        )
    }

    /** An in-memory, single-use start. Replayed or restored service intents cannot send credentials. */
    fun serviceStarted(id: String): Boolean {
        val current = attempt ?: return false
        if (current.id != id || current.cancelled || current.started.isCompleted || job?.isActive != true) return false
        serviceOwner = id
        return current.started.complete(Unit)
    }

    fun remainingTaskMillis(id: String): Long? = attempt?.takeIf { it.id == id }?.deadline?.remainingTaskMillis()

    fun cancel(
        id: String? = state.value.taskId,
        message: String = "认证已取消；已建立的网络连接不会退出",
        reason: LoginFailureReason = LoginFailureReason.CANCELLED,
    ) {
        val matchesActive = attempt != null && id == attempt?.id
        val matchesRetryContext = retryContext != null && (id == null || id == retryContext?.taskId)
        if ((reason == LoginFailureReason.CANCELLED || reason == LoginFailureReason.DEVICE_OFFLINE) &&
            (id == null || matchesActive || (attempt == null && matchesRetryContext))) {
            cancelWifiReadyWait()
            clearRetryContext(if (reason == LoginFailureReason.DEVICE_OFFLINE) "device_offline" else "user_cancelled")
        }
        val current = attempt ?: return
        if (id != current.id || current.cancelled) return
        current.cancelled = true
        current.cancelMessage = message
        current.cancelReason = reason
        attempted = true
        mutable.value = state.value.copy(message = "正在停止认证…", completed = false, needsChoice = false,
            outcome = LoginTaskOutcome.CANCELLED, failureReason = reason, diagnosticSummary = buildDiagnosticSummary())
        job?.cancel()
    }

    fun serviceStopped(id: String) {
        if (serviceOwner == id) serviceOwner = null
        if (attempt?.id == id && attempt?.deadlineReached != true) {
            cancel(id, "认证服务已停止，请手动检查联网状态")
        }
        evaluatePendingMobileDataRetry()
    }

    fun serviceTimedOut(id: String) {
        val current = attempt ?: return
        if (current.id == id) expire(current)
    }

    private fun expire(current: Attempt) {
        if (!owns(current)) return
        val reason = if (current.credentialsSubmitted) LoginFailureReason.VERIFICATION_TIMED_OUT
        else LoginFailureReason.TIMED_OUT
        publishResult(current, LoginResult("登录超时，已停止；请手动检查联网状态",
            mode = state.value.mode, problem = PortalProblem.TIMED_OUT, failureReason = reason))
        current.deadlineReached = true
        job?.cancel()
    }

    fun accountWillChange(id: String?) {
        val ctx = retryContext
        if (ctx != null && (id == null || ctx.accountId == id)) {
            clearRetryContext("account_modified")
        }
        if (id == null || attempt?.accountId == id) cancel(message = "本次账号资料发生变化，已停止认证，请手动重试")
    }

    fun deviceOfflineRequested() {
        attempted = true
        clearRetryContext("device_offline")
        cancel(message = "已请求注销在线设备；如需重新连接，请手动登录", reason = LoginFailureReason.DEVICE_OFFLINE)
    }

    suspend fun awaitStopped() { job?.join() }
}
