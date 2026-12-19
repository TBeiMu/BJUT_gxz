package io.github.tbeimu.gongxiaozhu.network

import io.github.tbeimu.gongxiaozhu.data.AccountDraft
import io.github.tbeimu.gongxiaozhu.data.NetworkMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

data class LoginResult(
    val message: String,
    val mode: NetworkMode? = null,
    val needsChoice: Boolean = false,
    val completed: Boolean = false,
    val problem: PortalProblem? = null,
    val failureReason: LoginFailureReason? = when {
        completed -> null
        needsChoice -> LoginFailureReason.NEEDS_CHOICE
        problem != null -> problem.toFailureReason()
        else -> null
    },
)

/** Confirmed connectivity is distinct from the lifetime of request cleanup. */
fun interface LoginProgress {
    operator fun invoke(message: String)
    fun deadline(): CampusLoginDeadline? = null
    fun modeIdentified(mode: NetworkMode) {}
    fun confirmed(result: LoginResult) {}
    fun credentialsSubmitting() {}
    suspend fun recoverTransport(): PortalTransport? = null
}

fun interface CampusAuthenticator {
    suspend fun login(transport: PortalTransport, mode: NetworkMode, credentials: suspend () -> AccountDraft?,
        progress: LoginProgress): LoginResult
}

/** Recognition and preflight never send credentials; the current dorm flow uses one login endpoint. */
class CampusLogin(private val monotonicClock: MonotonicClock = SystemMonotonicClock) : CampusAuthenticator {
    override suspend fun login(transport: PortalTransport, mode: NetworkMode, credentials: suspend () -> AccountDraft?,
        progress: LoginProgress): LoginResult {
        val deadline = progress.deadline() ?: CampusLoginDeadline.start(monotonicClock)
        val confirmed = ConfirmedState(deadline)
        val authBudget = deadline.remainingWorkMillis(CAMPUS_AUTH_TIMEOUT_MS)
        val result = if (authBudget == 0L) confirmed.failure(PortalProblem.TIMED_OUT) else try {
            withTimeoutOrNull(authBudget) { authenticate(transport, mode, credentials, progress, confirmed) }
                ?: confirmed.failure(
                    PortalProblem.TIMED_OUT,
                    if (confirmed.credentialsSubmitted) LoginFailureReason.VERIFICATION_TIMED_OUT
                    else LoginFailureReason.TIMED_OUT,
                )
        } catch (error: PortalException) {
            val reason = if (error.problem == PortalProblem.TIMED_OUT && confirmed.credentialsSubmitted) {
                LoginFailureReason.VERIFICATION_TIMED_OUT
            } else error.failureReason
            confirmed.failure(error.problem, reason)
        }
        // A stale gateway status or a rejected duplicate request does not prove lack of internet.
        // Recognition requires a valid campus response, but connectivity does not require result=1.
        // Keep this bounded check outside the authentication timeout so a lost reply can be reconciled.
        if (!result.completed && ((confirmed.dormRecognized && !confirmed.dormRechecked) ||
            (confirmed.mode == NetworkMode.PUBLIC_WIFI && confirmed.submissionPending))) {
            val reconciliationBudget = deadline.remainingWorkMillis(CAMPUS_RECONCILIATION_TIMEOUT_MS)
            if (reconciliationBudget > 0L) {
                progress("正在通过当前 WiFi 复核校园联网状态…")
                val activeTransport = confirmed.activeTransport ?: transport
                withTimeoutOrNull(reconciliationBudget) {
                    if (confirmed.dormRecognized && confirmed.submissionPending) verifyDormLogin(activeTransport, confirmed, progress)
                    else if (confirmed.dormRecognized) checkIpv4(activeTransport) { confirmed.success(internetConfirmed(), progress) }
                    else try {
                        if (requiredStatus(activeTransport, PortalEndpoint.PUBLIC_STATUS)) {
                            confirmed.success(alreadyAuthenticated(NetworkMode.PUBLIC_WIFI), progress)
                        }
                    } catch (_: PortalException) { }
                }
            }
        }
        return confirmed.result ?: if (deadline.workExpired() && result.problem != PortalProblem.TIMED_OUT) {
            confirmed.failure(
                PortalProblem.TIMED_OUT,
                if (confirmed.credentialsSubmitted) LoginFailureReason.VERIFICATION_TIMED_OUT
                else LoginFailureReason.TIMED_OUT,
            )
        } else result
    }

    private suspend fun authenticate(transport: PortalTransport, mode: NetworkMode, credentials: suspend () -> AccountDraft?,
        progress: LoginProgress, confirmed: ConfirmedState): LoginResult {
        var activeTransport = transport
        confirmed.activeTransport = activeTransport
        var recoveryUsed = false
        progress("正在检查校园认证状态…")
        var publicStatus: Boolean? = null
        var dormStatus: Boolean? = null
        val selected = if (mode == NetworkMode.AUTO) {
            var recognition = recognize(activeTransport, confirmed, progress)
            if (recognition.completed == null && recognition.publicStatus == null && recognition.dormStatus == null &&
                !recognition.timedOut && recognition.transientFailure != null && !recoveryUsed) {
                val recovered = progress.recoverTransport()
                if (recovered != null) {
                    recoveryUsed = true
                    activeTransport = recovered
                    confirmed.activeTransport = activeTransport
                    recognition = recognize(activeTransport, confirmed, progress)
                }
            }
            recognition.completed?.let { return it }
            publicStatus = recognition.publicStatus
            dormStatus = recognition.dormStatus
            when {
                publicStatus != null && dormStatus == null -> NetworkMode.PUBLIC_WIFI
                dormStatus != null && publicStatus == null -> NetworkMode.DORM_WIFI
                publicStatus != null && dormStatus != null -> return LoginResult(
                    "公共与宿舍认证端点均返回有效状态，请选择当前 WiFi 类型后手动登录",
                    needsChoice = true,
                    failureReason = LoginFailureReason.NEEDS_CHOICE,
                )
                recognition.timedOut -> return confirmed.failure(PortalProblem.TIMED_OUT)
                else -> return LoginResult(
                    "未识别到校园认证服务；请确认 WiFi。若接口发生变化，可手动选择网络类型重试",
                    failureReason = recognition.transientFailure ?: LoginFailureReason.RESPONSE,
                )
            }
        } else mode

        confirmed.mode = selected
        progress.modeIdentified(selected)
        val gatewayStatus = when (selected) {
            NetworkMode.PUBLIC_WIFI -> publicStatus ?: statusWithControlledRecovery(
                activeTransport, PortalEndpoint.PUBLIC_STATUS, recoveryUsed, progress,
            ) { fresh -> recoveryUsed = true; activeTransport = fresh; confirmed.activeTransport = fresh }
            NetworkMode.DORM_WIFI -> dormStatus ?: statusWithControlledRecovery(
                activeTransport, PortalEndpoint.DORM_STATUS, recoveryUsed, progress,
            ) { fresh -> recoveryUsed = true; activeTransport = fresh; confirmed.activeTransport = fresh }
            NetworkMode.AUTO -> error("Explicit mode required")
        }
        confirmed.dormRecognized = selected == NetworkMode.DORM_WIFI
        if (gatewayStatus) return confirmed.success(alreadyAuthenticated(selected), progress)
        // Check before reading/sending credentials even when the recognized gateway still says 0.
        if (confirmed.dormRecognized && dormStatus == null) {
            checkIpv4(activeTransport) { confirmed.success(internetConfirmed(), progress) }
            confirmed.result?.let { return it }
        }
        val account = credentials() ?: return LoginResult(
            "请先添加并设置默认校园网账号",
            selected,
            failureReason = LoginFailureReason.NO_ACCOUNT,
        )
        progress(if (selected == NetworkMode.PUBLIC_WIFI) "正在登录公共 WiFi…" else "正在登录宿舍 WiFi…")
        val request = if (selected == NetworkMode.PUBLIC_WIFI) publicLogin(account) else dormLogin(account)
        confirmed.credentialsSubmitted = true
        confirmed.submissionPending = true
        progress.credentialsSubmitting()
        val accepted = PortalParser.result(activeTransport.execute(request))
        confirmed.submissionPending = false
        if (!accepted) throw PortalException(PortalProblem.REJECTED)
        if (selected == NetworkMode.DORM_WIFI) return verifyDormLogin(activeTransport, confirmed, progress)
        if (!requiredStatus(activeTransport, PortalEndpoint.PUBLIC_STATUS)) throw PortalException(PortalProblem.UNCONFIRMED)
        return confirmed.success(LoginResult("公共 WiFi 认证成功", selected, completed = true), progress)
    }

    private suspend fun statusWithControlledRecovery(
        transport: PortalTransport,
        endpoint: PortalEndpoint,
        recoveryUsed: Boolean,
        progress: LoginProgress,
        onRecovered: (PortalTransport) -> Unit,
    ): Boolean = try {
        requiredStatus(transport, endpoint)
    } catch (error: PortalException) {
        if (!recoveryUsed && error.failureReason.isTransientNetworkFailure()) {
            val fresh = progress.recoverTransport()
            if (fresh != null) {
                onRecovered(fresh)
                requiredStatus(fresh, endpoint)
            } else throw error
        } else throw error
    }

    private suspend fun verifyDormLogin(transport: PortalTransport, confirmed: ConfirmedState,
        progress: LoginProgress): LoginResult = coroutineScope {
        val status = async {
            try {
                if (!requiredStatus(transport, PortalEndpoint.DORM_STATUS)) throw PortalException(PortalProblem.UNCONFIRMED)
                LoginResult("宿舍 WiFi 认证成功", NetworkMode.DORM_WIFI, completed = true)
            } catch (error: PortalException) {
                val reason = if (error.problem == PortalProblem.TIMED_OUT) LoginFailureReason.VERIFICATION_TIMED_OUT
                else error.failureReason
                LoginResult(error.problem.hint, NetworkMode.DORM_WIFI, problem = error.problem, failureReason = reason)
            }
        }
        val online = CompletableDeferred<Unit>()
        val internet = async { checkIpv4(transport) { online.complete(Unit) } }
        try {
            val result = select<LoginResult> {
                status.onAwait { gateway ->
                    if (gateway.completed) gateway else select {
                        online.onAwait { internetConfirmed() }
                        internet.onAwait { if (it) internetConfirmed() else gateway }
                    }
                }
                online.onAwait { internetConfirmed() }
                internet.onAwait { if (it) internetConfirmed() else status.await() }
            }
            confirmed.dormRechecked = true
            if (result.completed) confirmed.success(result, progress) else result
        } finally { status.cancel(); internet.cancel() }
    }

    private suspend fun checkIpv4(transport: PortalTransport, onConfirmed: () -> Unit): Boolean =
        try { transport.hasIpv4Internet(onConfirmed) } catch (_: PortalException) { false }

    private fun alreadyAuthenticated(mode: NetworkMode) = LoginResult(
        if (mode == NetworkMode.PUBLIC_WIFI) "公共 WiFi 已认证，无需重复登录" else "宿舍 WiFi 已认证，无需重复登录",
        mode, completed = true)

    private fun internetConfirmed() = LoginResult("宿舍 WiFi 已联网（IPv4 已验证），无需重复登录", NetworkMode.DORM_WIFI, completed = true)

    private data class AutomaticProbe(
        val mode: NetworkMode,
        val status: Boolean? = null,
        val completed: LoginResult? = null,
        val timedOut: Boolean = false,
        val transientFailure: LoginFailureReason? = null,
    )
    private data class AutomaticRecognition(
        val publicStatus: Boolean? = null,
        val dormStatus: Boolean? = null,
        val completed: LoginResult? = null,
        val timedOut: Boolean = false,
        val transientFailure: LoginFailureReason? = null,
    )

    /** Online proof can finish early; selecting a destination for credentials still waits for both probes. */
    private suspend fun recognize(transport: PortalTransport, confirmed: ConfirmedState,
        progress: LoginProgress): AutomaticRecognition = coroutineScope {
        val online = CompletableDeferred<AutomaticProbe>()
        val public = async { probe(transport, NetworkMode.PUBLIC_WIFI) }
        val dorm = async {
            val gateway = probe(transport, NetworkMode.DORM_WIFI)
            if (gateway.status != false) return@async gateway
            val internet = checkIpv4(transport) {
                online.complete(gateway.copy(completed = internetConfirmed()))
            }
            if (internet) gateway.copy(completed = internetConfirmed()) else gateway
        }
        suspend fun nextProbe(includePublic: Boolean) = select<AutomaticProbe> {
            if (includePublic) public.onAwait { it }
            online.onAwait { it }
            dorm.onAwait { it }
        }
        try {
            val first = nextProbe(includePublic = true)
            first.completed?.let { return@coroutineScope AutomaticRecognition(completed = confirmed.success(it, progress)) }
            val second = if (first.mode == NetworkMode.PUBLIC_WIFI) nextProbe(includePublic = false) else public.await()
            second.completed?.let { return@coroutineScope AutomaticRecognition(completed = confirmed.success(it, progress)) }
            val publicProbe = if (first.mode == NetworkMode.PUBLIC_WIFI) first else second
            val dormProbe = if (first.mode == NetworkMode.DORM_WIFI) first else second
            AutomaticRecognition(
                publicStatus = publicProbe.status,
                dormStatus = dormProbe.status,
                timedOut = publicProbe.timedOut || dormProbe.timedOut,
                transientFailure = publicProbe.transientFailure ?: dormProbe.transientFailure,
            )
        } finally {
            // coroutineScope waits for cancelled HTTP/DNS cleanup before releasing this login task.
            public.cancel(); dorm.cancel()
        }
    }

    private suspend fun probe(transport: PortalTransport, mode: NetworkMode): AutomaticProbe = try {
        val endpoint = if (mode == NetworkMode.PUBLIC_WIFI) PortalEndpoint.PUBLIC_STATUS else PortalEndpoint.DORM_STATUS
        val status = PortalParser.status(transport.execute(statusRequest(endpoint)))
        AutomaticProbe(mode, status, completed = if (status == true) alreadyAuthenticated(mode) else null)
    } catch (error: PortalException) {
        AutomaticProbe(
            mode = mode,
            timedOut = error.problem == PortalProblem.TIMED_OUT,
            transientFailure = error.failureReason.takeIf { it.isTransientNetworkFailure() },
        )
    }

    private suspend fun requiredStatus(transport: PortalTransport, endpoint: PortalEndpoint): Boolean =
        PortalParser.result(transport.execute(statusRequest(endpoint)))

    private fun statusRequest(endpoint: PortalEndpoint) = PortalRequest(endpoint, listOf("callback" to "dr1002"))

    private fun publicLogin(account: AccountDraft) = PortalRequest(PortalEndpoint.PUBLIC_LOGIN, listOf(
        "callback" to "dr1002", "DDDDD" to account.username, "upass" to account.password,
        "0MKKey" to "123456", "R1" to "0", "R2" to "", "R3" to "0", "R6" to "0",
        "para" to "00", "v6ip" to "", "terminal_type" to "1", "lang" to "zh-cn",
        "jsVersion" to "4.1", "v" to "1234",
    ))

    private fun dormLogin(account: AccountDraft) = PortalRequest(PortalEndpoint.DORM_LOGIN, listOf(
        "c" to "Portal", "a" to "login", "user_account" to "${account.username}@campus",
        "user_password" to account.password, "login_method" to "1",
    ))

    private class ConfirmedState(private val deadline: CampusLoginDeadline) {
        var mode: NetworkMode? = null
        var activeTransport: PortalTransport? = null
        var dormRecognized = false
        var dormRechecked = false
        var credentialsSubmitted = false
        var submissionPending = false
        var result: LoginResult? = null
            private set

        fun success(result: LoginResult, progress: LoginProgress): LoginResult {
            check(result.completed && !result.needsChoice)
            if (this.result == null && deadline.workExpired()) return failure(PortalProblem.TIMED_OUT)
            if (this.result == null) {
                this.result = result
                mode = result.mode
                progress.confirmed(result)
            }
            return this.result!!
        }

        fun failure(problem: PortalProblem, failureReason: LoginFailureReason = problem.toFailureReason()) =
            result ?: LoginResult(problem.hint, mode = mode, problem = problem, failureReason = failureReason)
    }
}
