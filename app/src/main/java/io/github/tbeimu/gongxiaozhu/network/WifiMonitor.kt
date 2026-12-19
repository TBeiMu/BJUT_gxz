package io.github.tbeimu.gongxiaozhu.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.LinkProperties
import android.net.RouteInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flowOn
import io.github.tbeimu.gongxiaozhu.billing.BillingSession
import io.github.tbeimu.gongxiaozhu.billing.HttpBillingSession

enum class DefaultNetworkType(val title: String) {
    UNKNOWN("未知"),
    NONE("无"),
    WIFI("WiFi"),
    CELLULAR("移动数据"),
    OTHER("其他"),
}

internal enum class WifiChangeKind {
    UNCHANGED,
    DISCONNECTED,
    IDENTITY_CHANGED,
    CRITICAL_IPV4_CHANGED,
    BECAME_READY,
    CONFIG_ONLY,
}

internal data class WifiLinkInspection(
    val ipv4Ready: Boolean,
    val ipv4Identity: String?,
    val configKey: String,
)

internal data class WifiCandidate(
    val handle: Long,
    val ipv4Ready: Boolean,
)

private val PUBLIC_PORTAL_IPV4: InetAddress = InetAddress.getByAddress(byteArrayOf(10, 21, 251.toByte(), 3))
private val DORM_PORTAL_IPV4: InetAddress = InetAddress.getByAddress(byteArrayOf(10, 21, 221.toByte(), 98))

internal fun inspectWifiLinkProperties(link: LinkProperties?): WifiLinkInspection {
    if (link == null) return WifiLinkInspection(ipv4Ready = false, ipv4Identity = null, configKey = "pending")
    val ipv4Addresses = link.linkAddresses.mapNotNull { candidate ->
        val address = candidate.address as? Inet4Address ?: return@mapNotNull null
        if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isAnyLocalAddress) null
        else address.hostAddress
    }.distinct().sorted()
    val hasPortalRoute = link.routes.any { route ->
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || route.type == RouteInfo.RTN_UNICAST) &&
            route.destination.address is Inet4Address &&
            (route.isDefaultRoute || route.matches(PUBLIC_PORTAL_IPV4) || route.matches(DORM_PORTAL_IPV4))
    }
    val routesKey = link.routes.map { it.toString() }.sorted().joinToString(",")
    val dnsKey = link.dnsServers.mapNotNull { it.hostAddress }.joinToString(",")
    return WifiLinkInspection(
        ipv4Ready = ipv4Addresses.isNotEmpty() && hasPortalRoute,
        ipv4Identity = ipv4Addresses.takeIf { it.isNotEmpty() }?.joinToString(","),
        configKey = "${ipv4Addresses.joinToString(",")}|$routesKey|$dnsKey",
    )
}

internal fun classifyDefaultNetwork(capabilities: NetworkCapabilities?): DefaultNetworkType = when {
    capabilities == null -> DefaultNetworkType.NONE
    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> DefaultNetworkType.OTHER
    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> DefaultNetworkType.WIFI
    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> DefaultNetworkType.CELLULAR
    else -> DefaultNetworkType.OTHER
}

internal fun selectPhysicalWifiHandle(
    candidates: List<WifiCandidate>,
    preferredHandle: Long?,
    activeHandle: Long?,
): Long? {
    if (candidates.isEmpty()) return null
    if (preferredHandle != null && candidates.any { it.handle == preferredHandle }) return preferredHandle
    if (activeHandle != null && candidates.any { it.handle == activeHandle }) return activeHandle
    return candidates.sortedWith(compareByDescending<WifiCandidate> { it.ipv4Ready }.thenBy { it.handle }).first().handle
}

internal fun classifyWifiChange(previous: WifiConnection?, next: WifiConnection?): WifiChangeKind {
    if (next == null) return if (previous == null) WifiChangeKind.UNCHANGED else WifiChangeKind.DISCONNECTED
    if (previous == null || previous.key != next.key) return WifiChangeKind.IDENTITY_CHANGED
    val ipv4Replaced = previous.ipv4Identity != null && next.ipv4Identity != previous.ipv4Identity
    val ipv4Lost = previous.ipv4Ready && !next.ipv4Ready
    if (ipv4Replaced || ipv4Lost) return WifiChangeKind.CRITICAL_IPV4_CHANGED
    if (!previous.ipv4Ready && next.ipv4Ready) return WifiChangeKind.BECAME_READY
    if (previous.configKey != next.configKey || previous.internetValidated != next.internetValidated ||
        previous.defaultNetwork != next.defaultNetwork) {
        return WifiChangeKind.CONFIG_ONLY
    }
    return WifiChangeKind.UNCHANGED
}

class WifiConnection(
    val key: String,
    val transport: PortalTransport,
    val nameLookup: AccountNameLookup? = null,
    val internetValidated: Boolean = false,
    val configKey: String = key,
    val ipv4Ready: Boolean = true,
    val ipv4Identity: String? = null,
    val defaultNetwork: DefaultNetworkType = DefaultNetworkType.UNKNOWN,
    val transportFactory: (() -> PortalTransport)? = null,
    val billingSession: (() -> BillingSession)? = null,
) {
    fun createFreshTransport(): PortalTransport = transportFactory?.invoke() ?: transport
    override fun toString() = "WifiConnection(network=<bound>)"
}

// VPNs can advertise their underlying WiFi transport. Only bind physical WiFi.
internal fun isPhysicalWifi(capabilities: NetworkCapabilities?): Boolean =
    capabilities?.let { isPhysicalWifi(it::hasTransport) } ?: false

internal fun isPhysicalWifi(hasTransport: (Int) -> Boolean): Boolean =
    hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !hasTransport(NetworkCapabilities.TRANSPORT_VPN)

/** Observes physical WiFi, including unvalidated captive networks; never requests/connects WiFi. */
class WifiMonitor(context: Context, private val onNetworkEvent: () -> Unit = {}) {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private fun buildBoundClient(selected: Network) = portalClientBuilder()
        .socketFactory(selected.socketFactory)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = selected.getAllByName(hostname).toList()
        }).build()

    private fun buildPortalTransport(selected: Network, client: okhttp3.OkHttpClient): PortalTransport {
        val ipv4Client = client.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS).build()
        return HttpPortalTransport(client, ipv4Client, BoundNetworkDns.onNetwork(selected, noCache = true))
    }

    val connections = callbackFlow {
        // Register first so changes during the initial snapshot still have ordered callbacks.
        val networks = linkedMapOf<Network, LinkProperties?>()
        val validated = mutableMapOf<Network, Boolean>()
        var preferredHandle: Long? = null
        fun publish() {
            val defaultNetworkType = classifyDefaultNetwork(
                manager.activeNetwork?.let { active -> manager.getNetworkCapabilities(active) },
            )
            val candidates = networks.entries.map { (network, link) ->
                WifiCandidate(network.networkHandle, inspectWifiLinkProperties(link).ipv4Ready)
            }
            val activeHandle = manager.activeNetwork?.takeIf { networks.containsKey(it) }?.networkHandle
            val chosenHandle = selectPhysicalWifiHandle(candidates, preferredHandle, activeHandle)
            preferredHandle = chosenHandle
            val selected = chosenHandle?.let { handle -> networks.keys.firstOrNull { it.networkHandle == handle } }
            if (selected == null) {
                trySend(null)
            } else {
                val inspection = inspectWifiLinkProperties(networks[selected])
                val client = buildBoundClient(selected)
                trySend(WifiConnection(
                    key = "${selected.networkHandle}:wifi",
                    transport = buildPortalTransport(selected, client),
                    nameLookup = HttpAccountNameLookup(client, BoundNetworkDns.onNetwork(selected)),
                    internetValidated = validated[selected] == true,
                    billingSession = { HttpBillingSession(client) },
                    configKey = inspection.configKey,
                    ipv4Ready = inspection.ipv4Ready,
                    ipv4Identity = inspection.ipv4Identity,
                    defaultNetwork = defaultNetworkType,
                    transportFactory = {
                        val freshClient = buildBoundClient(selected)
                        buildPortalTransport(selected, freshClient)
                    },
                ))
            }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val capabilities = manager.getNetworkCapabilities(network)
                if (capabilities != null && !isPhysicalWifi(capabilities)) return
                if (!networks.containsKey(network)) {
                    networks[network] = manager.getLinkProperties(network)
                    validated[network] = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                    publish()
                }
                onNetworkEvent()
            }
            override fun onLost(network: Network) {
                networks.remove(network)
                validated.remove(network)
                if (preferredHandle == network.networkHandle) preferredHandle = null
                publish()
                onNetworkEvent()
            }
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (!isPhysicalWifi(networkCapabilities)) {
                    networks.remove(network)
                    validated.remove(network)
                    if (preferredHandle == network.networkHandle) preferredHandle = null
                } else validated[network] = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                publish()
                onNetworkEvent()
            }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val capabilities = manager.getNetworkCapabilities(network)
                if (capabilities != null && !isPhysicalWifi(capabilities)) return
                networks[network] = linkProperties
                publish()
                onNetworkEvent()
            }
        }
        val mainHandler = Handler(Looper.getMainLooper())
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        manager.registerNetworkCallback(request, callback, mainHandler)
        try {
            @Suppress("DEPRECATION")
            manager.allNetworks.forEach { network ->
                if (isPhysicalWifi(manager.getNetworkCapabilities(network))) {
                    networks[network] = manager.getLinkProperties(network)
                    validated[network] = manager.getNetworkCapabilities(network)
                        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                }
            }
            publish()
            awaitClose()
        } finally {
            manager.unregisterNetworkCallback(callback)
        }
    }.flowOn(Dispatchers.Main.immediate).distinctUntilChangedBy {
        it?.let { wifi -> listOf(wifi.key, wifi.configKey, wifi.ipv4Ready, wifi.ipv4Identity, wifi.internetValidated, wifi.defaultNetwork) }
    }
}
