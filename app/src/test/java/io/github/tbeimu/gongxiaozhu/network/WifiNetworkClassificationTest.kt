package io.github.tbeimu.gongxiaozhu.network

import android.net.IpPrefix
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WifiNetworkClassificationTest {
    private fun linkAddress(ip: String, prefix: Int): LinkAddress {
        val ctor = LinkAddress::class.java.getDeclaredConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
        ctor.isAccessible = true
        return ctor.newInstance(InetAddress.getByName(ip), prefix)
    }

    private fun route(destinationIp: String, prefix: Int, gatewayIp: String? = null): RouteInfo {
        val prefixCtor = IpPrefix::class.java.getDeclaredConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
        prefixCtor.isAccessible = true
        val dest = prefixCtor.newInstance(InetAddress.getByName(destinationIp), prefix)
        val routeCtor = RouteInfo::class.java.getDeclaredConstructor(
            IpPrefix::class.java,
            InetAddress::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
        )
        routeCtor.isAccessible = true
        return routeCtor.newInstance(dest, gatewayIp?.let(InetAddress::getByName), "wlan0", RouteInfo.RTN_UNICAST)
    }

    @Test fun inspectsIpv4ReadinessAndConfigSeparatelyFromIdentity() {
        assertFalse(inspectWifiLinkProperties(null).ipv4Ready)

        val ipv6Only = LinkProperties().apply {
            setLinkAddresses(listOf(linkAddress("fe80::1", 64)))
        }
        assertFalse(inspectWifiLinkProperties(ipv6Only).ipv4Ready)

        val linkLocalIpv4 = LinkProperties().apply {
            interfaceName = "wlan0"
            setLinkAddresses(listOf(linkAddress("169.254.10.20", 16)))
            addRoute(route("0.0.0.0", 0, "169.254.10.1"))
        }
        assertFalse(inspectWifiLinkProperties(linkLocalIpv4).ipv4Ready)

        val noRouteIpv4 = LinkProperties().apply {
            setLinkAddresses(listOf(linkAddress("10.21.100.5", 16)))
        }
        val noRouteInspection = inspectWifiLinkProperties(noRouteIpv4)
        assertFalse(noRouteInspection.ipv4Ready)
        assertEquals("10.21.100.5", noRouteInspection.ipv4Identity)

        val portalRoute = LinkProperties().apply {
            interfaceName = "wlan0"
            setLinkAddresses(listOf(linkAddress("10.21.100.5", 16)))
            addRoute(route("10.21.0.0", 16, "10.21.0.1"))
            setDnsServers(listOf(InetAddress.getByName("10.21.1.1")))
        }
        val ready = inspectWifiLinkProperties(portalRoute)
        assertTrue(ready.ipv4Ready)
        assertEquals("10.21.100.5", ready.ipv4Identity)

        val reorderedDns = LinkProperties().apply {
            interfaceName = "wlan0"
            setLinkAddresses(listOf(linkAddress("10.21.100.5", 16)))
            addRoute(route("10.21.0.0", 16, "10.21.0.1"))
            setDnsServers(listOf(InetAddress.getByName("10.21.1.2"), InetAddress.getByName("10.21.1.1")))
        }
        val dnsUpdated = inspectWifiLinkProperties(reorderedDns)
        assertTrue(dnsUpdated.ipv4Ready)
        assertEquals(ready.ipv4Identity, dnsUpdated.ipv4Identity)
        assertNotEquals(ready.configKey, dnsUpdated.configKey)
    }

    @Test fun classifiesConfigChangesVsCriticalIpv4ReplacementVsRealSwitch() {
        val transport = PortalTransport { "" }
        val initializing = WifiConnection("100:wifi", transport, configKey = "pending", ipv4Ready = false, ipv4Identity = null)
        val ready = WifiConnection("100:wifi", transport, configKey = "cfg-1", ipv4Ready = true, ipv4Identity = "10.21.1.2", defaultNetwork = DefaultNetworkType.CELLULAR)
        val dnsUpdated = WifiConnection("100:wifi", transport, configKey = "cfg-2", ipv4Ready = true, ipv4Identity = "10.21.1.2", defaultNetwork = DefaultNetworkType.CELLULAR)
        val defaultChanged = WifiConnection("100:wifi", transport, configKey = "cfg-2", ipv4Ready = true, ipv4Identity = "10.21.1.2", defaultNetwork = DefaultNetworkType.WIFI)
        val validated = WifiConnection("100:wifi", transport, internetValidated = true, configKey = "cfg-2", ipv4Ready = true, ipv4Identity = "10.21.1.2", defaultNetwork = DefaultNetworkType.WIFI)
        val ipReplaced = WifiConnection("100:wifi", transport, configKey = "cfg-3", ipv4Ready = true, ipv4Identity = "10.21.9.9")
        val ipLost = WifiConnection("100:wifi", transport, configKey = "cfg-4", ipv4Ready = false, ipv4Identity = null)
        val otherWifi = WifiConnection("200:wifi", transport, configKey = "cfg-1", ipv4Ready = true, ipv4Identity = "10.21.1.2")

        assertEquals(WifiChangeKind.BECAME_READY, classifyWifiChange(initializing, ready))
        assertEquals(WifiChangeKind.CONFIG_ONLY, classifyWifiChange(ready, dnsUpdated))
        assertEquals(WifiChangeKind.CONFIG_ONLY, classifyWifiChange(dnsUpdated, defaultChanged))
        assertEquals(WifiChangeKind.CONFIG_ONLY, classifyWifiChange(defaultChanged, validated))
        assertEquals(WifiChangeKind.UNCHANGED, classifyWifiChange(validated, validated))
        assertEquals(WifiChangeKind.CRITICAL_IPV4_CHANGED, classifyWifiChange(ready, ipReplaced))
        assertEquals(WifiChangeKind.CRITICAL_IPV4_CHANGED, classifyWifiChange(ready, ipLost))
        assertEquals(WifiChangeKind.IDENTITY_CHANGED, classifyWifiChange(ready, otherWifi))
        assertEquals(WifiChangeKind.DISCONNECTED, classifyWifiChange(ready, null))
    }

    @Test fun multiWifiSelectionPrefersExistingBoundPhysicalWifiThenActiveThenReady() {
        val candidates = listOf(
            WifiCandidate(handle = 10L, ipv4Ready = false),
            WifiCandidate(handle = 20L, ipv4Ready = true),
            WifiCandidate(handle = 30L, ipv4Ready = true),
        )
        assertEquals(10L, selectPhysicalWifiHandle(candidates, preferredHandle = 10L, activeHandle = 30L))
        assertEquals(30L, selectPhysicalWifiHandle(candidates, preferredHandle = 99L, activeHandle = 30L))
        assertEquals(20L, selectPhysicalWifiHandle(candidates, preferredHandle = null, activeHandle = null))
        assertNull(selectPhysicalWifiHandle(emptyList(), preferredHandle = 10L, activeHandle = 20L))
    }

    @Test fun mobileDataTransitionHandlesBaselineUnknownDualSimAndToggleBack() {
        assertEquals(MobileDataTransition.NONE, classifyMobileDataTransition(MobileDataState.Unknown, MobileDataState.Unknown))
        assertEquals(MobileDataTransition.BASELINE, classifyMobileDataTransition(MobileDataState.Unknown, MobileDataState.Known(1, true)))
        assertEquals(MobileDataTransition.BASELINE, classifyMobileDataTransition(MobileDataState.Unknown, MobileDataState.Known(1, false)))
        assertEquals(MobileDataTransition.TURNED_OFF, classifyMobileDataTransition(MobileDataState.Known(1, true), MobileDataState.Known(1, false)))
        assertEquals(MobileDataTransition.TURNED_ON, classifyMobileDataTransition(MobileDataState.Known(1, false), MobileDataState.Known(1, true)))
        assertEquals(MobileDataTransition.SUBSCRIPTION_CHANGED, classifyMobileDataTransition(MobileDataState.Known(1, true), MobileDataState.Known(2, false)))
        assertEquals(MobileDataTransition.NONE, classifyMobileDataTransition(MobileDataState.Known(1, true), MobileDataState.Unknown))
        assertEquals(MobileDataTransition.NONE, classifyMobileDataTransition(MobileDataState.Known(1, true), MobileDataState.Known(1, true)))
    }

    @Test fun physicalWifiExcludesVpnAndCellular() {
        assertTrue(isPhysicalWifi { it == NetworkCapabilities.TRANSPORT_WIFI })
        assertFalse(isPhysicalWifi { it == NetworkCapabilities.TRANSPORT_WIFI || it == NetworkCapabilities.TRANSPORT_VPN })
        assertFalse(isPhysicalWifi { it == NetworkCapabilities.TRANSPORT_CELLULAR })
    }
}
