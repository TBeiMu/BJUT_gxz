package io.github.tbeimu.gongxiaozhu.network

import io.github.tbeimu.gongxiaozhu.data.AccountDraft
import io.github.tbeimu.gongxiaozhu.data.NetworkMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CampusWifiCoexistenceTest {
    private val account = AccountDraft(label = "虚构账号", username = "fictional-user", password = "offline-fixture")

    @Test fun unvalidatedWifiWithCellularAsDefaultAuthenticatesThroughBoundWifiImmediatelyWhenStable() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var submissions = 0
        val starts = mutableListOf<String>()
        val transport = PortalTransport { request ->
            when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> if (submissions == 0) "{\"result\":0}" else "{\"result\":1}"
                PortalEndpoint.DORM_STATUS -> throw PortalException(PortalProblem.CONNECTION)
                PortalEndpoint.PUBLIC_LOGIN -> { submissions++; "{\"result\":1}" }
                else -> error("Unexpected endpoint")
            }
        }
        val wifi = WifiConnection(
            key = "500:wifi",
            transport = transport,
            internetValidated = false,
            configKey = "cfg-1",
            ipv4Ready = true,
            ipv4Identity = "10.21.10.2",
            defaultNetwork = DefaultNetworkType.CELLULAR,
        )
        val controller = CampusLoginController(backgroundScope, CampusLogin(clock), { account }, starts::add, {}, clock)
        controller.mobileDataChanged(MobileDataState.Known(1, true))
        controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        controller.wifiChanged(wifi)
        controller.enterForeground()
        runCurrent()

        assertEquals(0L, testScheduler.currentTime)
        assertEquals(1, starts.size)
        assertTrue(controller.serviceStarted(starts.single()))
        runCurrent()
        assertEquals(LoginTaskOutcome.SUCCESS, controller.state.value.outcome)
        assertTrue(controller.state.value.completed)
        assertEquals(1, submissions)
        assertEquals(DefaultNetworkType.CELLULAR, controller.state.value.diagnosticSummary.defaultNetwork)
    }

    @Test fun unreadyWifiWaitsForIpv4WithoutConsumingAutoLoginAndStartsImmediatelyWhenReady() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val starts = mutableListOf<String>()
        val transport = PortalTransport { request ->
            when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> "{\"result\":1}"
                PortalEndpoint.DORM_STATUS -> throw PortalException(PortalProblem.CONNECTION)
                else -> error("Must not send credentials when already authenticated")
            }
        }
        val initializing = WifiConnection("501:wifi", transport, configKey = "pending", ipv4Ready = false, ipv4Identity = null, defaultNetwork = DefaultNetworkType.CELLULAR)
        val ready = WifiConnection("501:wifi", transport, configKey = "ready", ipv4Ready = true, ipv4Identity = "10.21.10.3", defaultNetwork = DefaultNetworkType.CELLULAR)
        val controller = CampusLoginController(backgroundScope, CampusLogin(clock), { error("No credentials expected") }, starts::add, {}, clock)
        controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        controller.wifiChanged(initializing)
        controller.enterForeground()
        runCurrent()

        assertTrue(starts.isEmpty())
        assertEquals("正在连接…", controller.state.value.message)

        advanceTimeBy(400)
        controller.wifiChanged(ready)
        runCurrent()
        assertEquals(1, starts.size)
        assertTrue(controller.serviceStarted(starts.single()))
        runCurrent()
        assertEquals(LoginTaskOutcome.SUCCESS, controller.state.value.outcome)
        assertTrue(controller.state.value.completed)
    }

    @Test fun dnsRouteDefaultNetworkAndValidationUpdatesDoNotCancelRunningAuthentication() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val gate = CompletableDeferred<Unit>()
        var submissions = 0
        val starts = mutableListOf<String>()
        val transport = PortalTransport { request ->
            when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> {
                    if (submissions == 0) { gate.await(); "{\"result\":0}" } else "{\"result\":1}"
                }
                PortalEndpoint.DORM_STATUS -> throw PortalException(PortalProblem.CONNECTION)
                PortalEndpoint.PUBLIC_LOGIN -> { submissions++; "{\"result\":1}" }
                else -> error("Unexpected endpoint")
            }
        }
        fun snapshot(cfg: String, validated: Boolean = false, defaultNet: DefaultNetworkType = DefaultNetworkType.CELLULAR) =
            WifiConnection("502:wifi", transport, internetValidated = validated, configKey = cfg,
                ipv4Ready = true, ipv4Identity = "10.21.2.8", defaultNetwork = defaultNet)

        val controller = CampusLoginController(backgroundScope, CampusLogin(clock), { account }, starts::add, {}, clock)
        controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        controller.wifiChanged(snapshot("cfg-1"))
        controller.enterForeground()
        runCurrent()
        assertTrue(controller.serviceStarted(starts.single()))
        runCurrent()

        // Burst of DNS, route, default network, and validation updates on the same physical WiFi.
        repeat(10) { idx ->
            controller.wifiChanged(snapshot("cfg-dns-$idx", validated = idx % 2 == 0,
                defaultNet = if (idx % 2 == 0) DefaultNetworkType.CELLULAR else DefaultNetworkType.WIFI))
            runCurrent()
        }
        assertTrue(controller.state.value.running)
        assertEquals(1, starts.size)
        assertTrue(controller.state.value.diagnosticSummary.configUpdatedOnly)

        gate.complete(Unit)
        runCurrent()
        assertEquals(LoginTaskOutcome.SUCCESS, controller.state.value.outcome)
        assertTrue(controller.state.value.completed)
        assertEquals(1, submissions)
        assertEquals(1, starts.size)
    }

    @Test fun criticalIpv4ReplacementCancelsRunningAuthenticationSafely() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var cancelled = false
        val starts = mutableListOf<String>()
        val transport = PortalTransport {
            try { kotlinx.coroutines.awaitCancellation() } finally { cancelled = true }
        }
        val original = WifiConnection("503:wifi", transport, configKey = "cfg-1", ipv4Ready = true, ipv4Identity = "10.21.2.10")
        val replaced = WifiConnection("503:wifi", transport, configKey = "cfg-2", ipv4Ready = true, ipv4Identity = "10.21.9.99")

        val controller = CampusLoginController(backgroundScope, CampusLogin(clock), { error("Must not read credentials") }, starts::add, {}, clock)
        controller.configure(true, true, NetworkMode.PUBLIC_WIFI, "acc-1")
        controller.wifiChanged(original)
        controller.enterForeground()
        runCurrent()
        assertTrue(controller.serviceStarted(starts.single()))
        runCurrent()

        controller.wifiChanged(replaced)
        runCurrent()
        assertTrue(cancelled)
        assertEquals(LoginTaskOutcome.CANCELLED, controller.state.value.outcome)
        assertEquals(LoginFailureReason.WIFI_CHANGED, controller.state.value.failureReason)
    }

    @Test fun singleControlledRecoveryHandlesTransientPreCredentialFailureWithoutResendingCredentials() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var transportCreations = 0
        var statusAttempts = 0
        var credentialReads = 0
        var loginSubmissions = 0
        val starts = mutableListOf<String>()

        val brokenTransport = PortalTransport { request ->
            statusAttempts++
            assertEquals(PortalEndpoint.PUBLIC_STATUS, request.endpoint)
            throw PortalException(PortalProblem.CONNECTION, LoginFailureReason.NETWORK_UNREACHABLE)
        }
        val recoveredTransport = PortalTransport { request ->
            when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> {
                    statusAttempts++
                    if (loginSubmissions == 0) "{\"result\":0}" else "{\"result\":1}"
                }
                PortalEndpoint.PUBLIC_LOGIN -> { loginSubmissions++; "{\"result\":1}" }
                else -> error("Unexpected endpoint")
            }
        }
        val wifi = WifiConnection(
            key = "504:wifi",
            transport = brokenTransport,
            configKey = "cfg-1",
            ipv4Ready = true,
            ipv4Identity = "10.21.5.5",
            defaultNetwork = DefaultNetworkType.CELLULAR,
            transportFactory = { transportCreations++; recoveredTransport },
        )
        val controller = CampusLoginController(backgroundScope, CampusLogin(clock), {
            credentialReads++; account
        }, starts::add, {}, clock)
        controller.configure(true, true, NetworkMode.PUBLIC_WIFI, "acc-1")
        controller.wifiChanged(wifi)
        controller.enterForeground()
        runCurrent()
        assertTrue(controller.serviceStarted(starts.single()))
        runCurrent()

        advanceTimeBy(CONFIG_STABLE_DEBOUNCE_MS)
        runCurrent()
        assertEquals(LoginTaskOutcome.SUCCESS, controller.state.value.outcome)
        assertEquals(1, transportCreations)
        assertEquals(1, credentialReads)
        assertEquals(1, loginSubmissions)
        assertEquals(3, statusAttempts)
        assertTrue(controller.state.value.diagnosticSummary.controlledRecoveryAttempted)
        assertTrue(controller.state.value.diagnostics.any { it.step == LoginStep.NETWORK_RECOVERY })
    }

    @Test fun controlledRecoveryRunsAtMostOnceAndNeverAfterCredentialSubmission() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var transportCreations = 0
        var loginSubmissions = 0
        val starts = mutableListOf<String>()
        val transport = PortalTransport { request ->
            when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> "{\"result\":0}"
                PortalEndpoint.PUBLIC_LOGIN -> { loginSubmissions++; throw PortalException(PortalProblem.CONNECTION) }
                else -> error("Unexpected endpoint")
            }
        }
        val wifi = WifiConnection(
            key = "505:wifi",
            transport = transport,
            ipv4Ready = true,
            ipv4Identity = "10.21.5.6",
            transportFactory = { transportCreations++; transport },
        )
        val controller = CampusLoginController(backgroundScope, CampusLogin(clock), { account }, starts::add, {}, clock)
        controller.configure(true, true, NetworkMode.PUBLIC_WIFI, "acc-1")
        controller.wifiChanged(wifi)
        controller.enterForeground()
        runCurrent()
        assertTrue(controller.serviceStarted(starts.single()))
        runCurrent()

        assertEquals(0, transportCreations)
        assertEquals(1, loginSubmissions)
        assertEquals(LoginTaskOutcome.FAILED, controller.state.value.outcome)
        assertEquals(LoginFailureReason.CONNECTION, controller.state.value.failureReason)
    }

    @Test fun ordinaryNonCampusWifiNeverSendsCredentialsAndIsNotRetryable() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val starts = mutableListOf<String>()
        val transport = PortalTransport { "<html>home router</html>" }
        val wifi = WifiConnection("506:wifi", transport, ipv4Ready = true, ipv4Identity = "192.168.1.5", defaultNetwork = DefaultNetworkType.CELLULAR)
        val controller = CampusLoginController(backgroundScope, CampusLogin(clock), { error("No credentials allowed") }, starts::add, {}, clock)
        controller.mobileDataChanged(MobileDataState.Known(1, true))
        controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        controller.wifiChanged(wifi)
        controller.enterForeground()
        runCurrent()
        assertTrue(controller.serviceStarted(starts.single()))
        runCurrent()
        controller.serviceStopped(starts.single())
        assertEquals(LoginFailureReason.RESPONSE, controller.state.value.failureReason)

        controller.mobileDataChanged(MobileDataState.Known(1, false))
        runCurrent()
        assertEquals(1, starts.size)
    }

    @Test fun dormWifiWithMobileDataOnAuthenticatesStrictlyThroughBoundWifi() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var submissions = 0
        var ipv4Checks = 0
        val starts = mutableListOf<String>()
        val transport = object : PortalTransport {
            override suspend fun execute(request: PortalRequest): String = when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> throw PortalException(PortalProblem.CONNECTION)
                PortalEndpoint.DORM_STATUS -> if (submissions == 0) "{\"result\":0}" else "{\"result\":1}"
                PortalEndpoint.DORM_LOGIN -> { submissions++; "{\"result\":1}" }
                else -> error("Unexpected endpoint")
            }
            override suspend fun hasIpv4Internet(): Boolean { ipv4Checks++; return submissions > 0 }
        }
        val wifi = WifiConnection("507:wifi", transport, internetValidated = false, ipv4Ready = true,
            ipv4Identity = "10.21.221.15", defaultNetwork = DefaultNetworkType.CELLULAR)
        val controller = CampusLoginController(backgroundScope, CampusLogin(clock), { account }, starts::add, {}, clock)
        controller.mobileDataChanged(MobileDataState.Known(1, true))
        controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        controller.wifiChanged(wifi)
        controller.enterForeground()
        runCurrent()
        assertTrue(controller.serviceStarted(starts.single()))
        runCurrent()
        assertEquals(LoginTaskOutcome.SUCCESS, controller.state.value.outcome)
        assertEquals(NetworkMode.DORM_WIFI, controller.state.value.mode)
        assertEquals(1, submissions)
        assertTrue(ipv4Checks >= 1)
    }

    @Test fun autoModeControlledRecoveryRecoversTransientDualProbeFailure() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var recoveries = 0
        var submissions = 0
        val starts = mutableListOf<String>()
        val initial = PortalTransport { throw PortalException(PortalProblem.CONNECTION, LoginFailureReason.DNS_FAILURE) }
        val fresh = PortalTransport { request ->
            when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> if (submissions == 0) "{\"result\":0}" else "{\"result\":1}"
                PortalEndpoint.DORM_STATUS -> throw PortalException(PortalProblem.CONNECTION)
                PortalEndpoint.PUBLIC_LOGIN -> { submissions++; "{\"result\":1}" }
                else -> error("Unexpected endpoint")
            }
        }
        val wifi = WifiConnection("508:wifi", initial, ipv4Ready = true, ipv4Identity = "10.21.7.7",
            defaultNetwork = DefaultNetworkType.CELLULAR, transportFactory = { recoveries++; fresh })
        val controller = CampusLoginController(backgroundScope, CampusLogin(clock), { account }, starts::add, {}, clock)
        controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        controller.wifiChanged(wifi)
        controller.enterForeground(); runCurrent()
        assertTrue(controller.serviceStarted(starts.single())); runCurrent()
        advanceTimeBy(CONFIG_STABLE_DEBOUNCE_MS); runCurrent()
        assertEquals(LoginTaskOutcome.SUCCESS, controller.state.value.outcome)
        assertEquals(1, recoveries)
        assertEquals(1, submissions)
    }
}
