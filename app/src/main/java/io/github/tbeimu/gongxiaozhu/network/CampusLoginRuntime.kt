package io.github.tbeimu.gongxiaozhu.network

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import io.github.tbeimu.gongxiaozhu.data.createAccountRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A stopped observer cannot attest that WiFi is disconnected or still available. */
sealed interface WifiObservation {
    data object Suspended : WifiObservation
    data class Current(val connection: WifiConnection?) : WifiObservation
}

/** Shared account repository and a bounded authentication lifetime, independent of the UI. */
class CampusLoginRuntime private constructor(context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val trafficHistory = io.github.tbeimu.gongxiaozhu.billing.createTrafficHistory(context)
    val accounts = createAccountRepository(context, trafficHistory::retain)
    val billingCache = io.github.tbeimu.gongxiaozhu.billing.createBillingCacheRepository(context)
    val scheduleImport = io.github.tbeimu.gongxiaozhu.schedule.ScheduleImportRuntime.get(context)
    val academic = io.github.tbeimu.gongxiaozhu.academic.AcademicController(scope,
        io.github.tbeimu.gongxiaozhu.academic.createAcademicRepository(context),
        io.github.tbeimu.gongxiaozhu.academic.academicNetworks(context),
        credentials = io.github.tbeimu.gongxiaozhu.academic.createAcademicCredentialsRepository(context),
        defaultUsername = { if (storageBlocked.value) "" else accounts.state.value?.defaultAccount?.username.orEmpty() })
    val connectionNotice = CampusConnectionNotice(scope)
    private val blocked = MutableStateFlow(false)
    val storageBlocked = blocked.asStateFlow()
    private val wifi = MutableStateFlow<WifiObservation>(WifiObservation.Suspended)
    val connections = wifi.asStateFlow()
    private val mobileData = AndroidMobileDataMonitor(context, scope)
    private val monitor = WifiMonitor(context) { mobileData.refresh() }
    private var monitoring: Job? = null
    private var foreground = false
    val controller = CampusLoginController(scope, CampusLogin(),
        credentials = { id -> withContext(Dispatchers.IO) { accounts.credentialsForLogin(id) } },
        startService = { id -> ContextCompat.startForegroundService(context,
            Intent(context, CampusLoginService::class.java).putExtra(CampusLoginService.TASK_ID, id)); Unit },
        storageFailure = { blocked.value = true },
        onMobileDataObservationChanged = { active -> mobileData.setActiveObservation(active) })
    val accountNames = AccountNameController(scope, accounts, { blocked.value = true }, controller::isAuthenticatedOn)

    init {
        scope.launch { mobileData.state.collect(controller::mobileDataChanged) }
        scope.launch { controller.state.collect {
            connectionNotice.update(it)
            accountNames.authenticationChanged()
            if (!it.running && !foreground) stopMonitoring()
        } }
        scope.launch { connections.collect(accountNames::wifiObserved) }
        scope.launch { blocked.collect { accountNames.storageAvailable(!it) } }
        scope.launch { scheduleImport.controller.state.collect {
            accountNames.scheduleIdentity(if (it.loading || it.blocked) null else it.data.identity, ready = !it.loading)
        } }
    }

    fun enterForeground() {
        foreground = true
        academic.enterForeground()
        mobileData.refresh()
        if (monitoring == null) {
            controller.awaitWifiSnapshot()
            monitoring = scope.launch {
                monitor.connections.collect {
                    wifi.value = WifiObservation.Current(it)
                    controller.wifiChanged(it)
                    // Restoring the same WiFi can renew authentication without changing LoginUiState.
                    accountNames.authenticationChanged()
                    connectionNotice.resumeObservation(controller.state.value)
                }
            }
        }
        controller.enterForeground()
        accountNames.enterForeground()
    }

    fun foregroundFocusResumed() {
        if (!foreground) return
        mobileData.refresh()
        controller.foregroundFocusResumed()
    }

    fun leaveForeground() {
        foreground = false
        academic.leaveForeground()
        accountNames.leaveForeground()
        connectionNotice.setVisible(false)
        controller.leaveForeground()
        if (!controller.state.value.running) stopMonitoring()
    }

    private fun stopMonitoring() {
        monitoring?.cancel()
        monitoring = null
        mobileData.stop()
        wifi.value = WifiObservation.Suspended
        connectionNotice.suspendObservation()
    }
    fun storageReloaded() { blocked.value = false; accountNames.storageAvailable(true) }
    fun storageUnavailable() { blocked.value = true }

    companion object {
        @Volatile private var instance: CampusLoginRuntime? = null
        fun get(context: Context): CampusLoginRuntime = instance ?: synchronized(this) {
            instance ?: CampusLoginRuntime(context.applicationContext).also { instance = it }
        }
    }
}
