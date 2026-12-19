package io.github.tbeimu.gongxiaozhu.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface MobileDataState {
    data object Unknown : MobileDataState
    data class Known(val subscriptionId: Int, val enabled: Boolean) : MobileDataState
}

internal enum class MobileDataTransition {
    NONE,
    BASELINE,
    TURNED_OFF,
    TURNED_ON,
    SUBSCRIPTION_CHANGED,
}

internal fun classifyMobileDataTransition(
    previous: MobileDataState,
    next: MobileDataState,
): MobileDataTransition {
    if (next !is MobileDataState.Known) return MobileDataTransition.NONE
    if (previous !is MobileDataState.Known) return MobileDataTransition.BASELINE
    if (previous.subscriptionId != next.subscriptionId) return MobileDataTransition.SUBSCRIPTION_CHANGED
    return when {
        previous.enabled && !next.enabled -> MobileDataTransition.TURNED_OFF
        !previous.enabled && next.enabled -> MobileDataTransition.TURNED_ON
        else -> MobileDataTransition.NONE
    }
}

interface MobileDataObserver {
    val state: StateFlow<MobileDataState>
    fun refresh()
    fun setActiveObservation(active: Boolean)
    fun stop()
}

/**
 * Event-driven mobile data observer using ACCESS_NETWORK_STATE only.
 * Registers cellular callback and low-frequency supplemental polling strictly while
 * retry observation is active in the foreground; never polls permanently.
 */
class AndroidMobileDataMonitor(
    context: Context,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pollIntervalMs: Long = MOBILE_DATA_POLL_INTERVAL_MS,
) : MobileDataObserver {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val telephony = appContext.getSystemService(TelephonyManager::class.java)
    private val mutable = MutableStateFlow<MobileDataState>(MobileDataState.Unknown)
    override val state: StateFlow<MobileDataState> = mutable.asStateFlow()

    private var observing = false
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null
    private var defaultCallback: ConnectivityManager.NetworkCallback? = null
    private var pollJob: Job? = null
    private var readJob: Job? = null
    private var refreshQueued = false

    override fun setActiveObservation(active: Boolean) {
        if (observing == active) {
            if (active) refresh()
            return
        }
        observing = active
        if (active) {
            registerCallbacks()
            refresh()
            pollJob?.cancel()
            pollJob = scope.launch {
                while (isActive && observing) {
                    delay(pollIntervalMs)
                    if (observing) refresh()
                }
            }
        } else {
            stopInternal()
        }
    }

    override fun refresh() {
        if (readJob?.isActive == true) {
            refreshQueued = true
            return
        }
        readJob = scope.launch {
            do {
                refreshQueued = false
                val reading = withContext(io) { readCurrentState() }
                mutable.value = reading
            } while (refreshQueued && isActive)
        }
    }

    override fun stop() {
        observing = false
        stopInternal()
    }

    private fun stopInternal() {
        refreshQueued = false
        pollJob?.cancel()
        pollJob = null
        readJob?.cancel()
        readJob = null
        cellularCallback?.let { registered ->
            runCatching { connectivity.unregisterNetworkCallback(registered) }
        }
        cellularCallback = null
        defaultCallback?.let { registered ->
            runCatching { connectivity.unregisterNetworkCallback(registered) }
        }
        defaultCallback = null
    }

    private fun registerCallbacks() {
        val handler = Handler(Looper.getMainLooper())
        if (cellularCallback == null) {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = refresh()
                override fun onLost(network: Network) = refresh()
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = refresh()
            }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            if (runCatching { connectivity.registerNetworkCallback(request, callback, handler) }.isSuccess) {
                cellularCallback = callback
            }
        }
        if (defaultCallback == null) {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = refresh()
                override fun onLost(network: Network) = refresh()
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = refresh()
            }
            if (runCatching { connectivity.registerDefaultNetworkCallback(callback, handler) }.isSuccess) {
                defaultCallback = callback
            }
        }
    }

    private fun readCurrentState(): MobileDataState {
        return try {
            val manager = telephony ?: return MobileDataState.Unknown
            val subId = SubscriptionManager.getDefaultDataSubscriptionId()
            if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return MobileDataState.Unknown
            val subTelephony = manager.createForSubscriptionId(subId)
            MobileDataState.Known(subId, subTelephony.isDataEnabled)
        } catch (_: SecurityException) {
            MobileDataState.Unknown
        } catch (_: RuntimeException) {
            MobileDataState.Unknown
        }
    }

    companion object {
        const val MOBILE_DATA_POLL_INTERVAL_MS = 1_500L
    }
}
