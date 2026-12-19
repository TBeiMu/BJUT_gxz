package io.github.tbeimu.gongxiaozhu.network

import io.github.tbeimu.gongxiaozhu.data.AccountDraft
import io.github.tbeimu.gongxiaozhu.data.NetworkMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CampusLoginTimeoutTest {
    private enum class Gateway(val mode: NetworkMode, val status: PortalEndpoint, val login: PortalEndpoint,
        val otherStatus: PortalEndpoint) {
        PUBLIC(NetworkMode.PUBLIC_WIFI, PortalEndpoint.PUBLIC_STATUS, PortalEndpoint.PUBLIC_LOGIN, PortalEndpoint.DORM_STATUS),
        DORM(NetworkMode.DORM_WIFI, PortalEndpoint.DORM_STATUS, PortalEndpoint.DORM_LOGIN, PortalEndpoint.PUBLIC_STATUS),
    }

    private class Fixture(scope: CoroutineScope, transport: PortalTransport, mode: NetworkMode = NetworkMode.AUTO,
        monotonicClock: MonotonicClock = SystemMonotonicClock) {
        val starts = mutableListOf<String>()
        var credentialReads = 0
        val notice = CampusConnectionNotice(scope).apply { setVisible(true) }
        val controller = CampusLoginController(scope, CampusLogin(), {
            credentialReads++
            AccountDraft(label = "虚构账号", username = "fictional-timeout", password = "fictional-timeout-password")
        }, starts::add, {}, monotonicClock)

        init {
            scope.launch { controller.state.collect(notice::update) }
            controller.configure(true, true, mode, "fictional-account")
            controller.wifiChanged(WifiConnection("fictional-wifi", transport))
            controller.enterForeground()
            check(controller.serviceStarted(starts.single()))
        }

        fun assertTimedOut(mode: NetworkMode?) {
            val result = controller.state.value
            assertEquals(mode, result.mode)
            assertEquals(LoginTaskOutcome.TIMED_OUT, result.outcome)
            assertTrue(result.message.startsWith("登录超时"))
            assertFalse(result.completed)
            assertFalse(result.running)
            assertEquals(CampusTitlePhase.TIMED_OUT, notice.state.value?.phase)
        }
    }

    @Test fun autoUsesEitherRecognizedGatewayEvenWhenTheOtherProbeTimesOut() = runTest {
        for (gateway in Gateway.entries) {
            val requests = mutableListOf<PortalEndpoint>()
            val fixture = Fixture(backgroundScope, PortalTransport { request ->
                requests += request.endpoint
                when (request.endpoint) {
                    gateway.status -> if (gateway.login in requests) "{\"result\":1}" else "{\"result\":0}"
                    gateway.otherStatus -> { delay(500); throw PortalException(PortalProblem.TIMED_OUT) }
                    gateway.login -> { delay(100); "{\"result\":1}" }
                    else -> error("Unexpected credential destination")
                }
            })
            runCurrent()
            advanceTimeBy(499); runCurrent()
            assertEquals(0, fixture.credentialReads)
            assertEquals(CampusTitlePhase.CONNECTING, fixture.notice.state.value?.phase)
            advanceTimeBy(101); runCurrent()
            assertEquals(LoginTaskOutcome.SUCCESS, fixture.controller.state.value.outcome)
            assertEquals(gateway.mode, fixture.controller.state.value.mode)
            assertEquals(CampusTitlePhase.CONNECTED, fixture.notice.state.value?.phase)
            assertEquals(1, fixture.credentialReads)
            assertEquals(listOf(gateway.login), requests.filter { it in Gateway.entries.map(Gateway::login) })
        }
    }

    @Test fun slowNonTargetRecognitionCannotTriggerTheSelectedGatewaysTitleTimeout() = runTest {
        for (gateway in Gateway.entries) {
            var submissions = 0
            val fixture = Fixture(backgroundScope, PortalTransport { request ->
                when (request.endpoint) {
                    gateway.status -> if (submissions == 0) "{\"result\":0}" else "{\"result\":1}"
                    gateway.otherStatus -> { delay(8000); throw PortalException(PortalProblem.TIMED_OUT) }
                    gateway.login -> { submissions++; delay(200); "{\"result\":1}" }
                    else -> error("Unexpected credential destination")
                }
            })
            runCurrent()
            advanceTimeBy(8000); runCurrent()
            assertEquals(gateway.mode, fixture.controller.state.value.mode)
            assertEquals(CampusTitlePhase.CONNECTING, fixture.notice.state.value?.phase)
            advanceTimeBy(200); runCurrent()
            assertEquals(LoginTaskOutcome.SUCCESS, fixture.controller.state.value.outcome)
            assertEquals(CampusTitlePhase.CONNECTED, fixture.notice.state.value?.phase)
            assertEquals(1, submissions)
            assertEquals(1, fixture.credentialReads)
        }
    }

    @Test fun autoPreservesSubmissionAndConfirmationTimeoutsForEitherGateway() = runTest {
        for (gateway in Gateway.entries) for (timeoutOnSubmit in listOf(false, true)) {
            var submissions = 0
            val fixture = Fixture(backgroundScope, PortalTransport { request ->
                when (request.endpoint) {
                    gateway.status -> {
                        if (submissions == 0) "{\"result\":0}"
                        else { delay(2000); throw PortalException(PortalProblem.TIMED_OUT) }
                    }
                    gateway.otherStatus -> { delay(200); throw PortalException(PortalProblem.TIMED_OUT) }
                    gateway.login -> {
                        submissions++
                        if (timeoutOnSubmit) { delay(2000); throw PortalException(PortalProblem.TIMED_OUT) }
                        "{\"result\":1}"
                    }
                    else -> error("Unexpected credential destination")
                }
            })
            runCurrent()
            advanceTimeBy(2199); runCurrent()
            assertEquals(CampusTitlePhase.CONNECTING, fixture.notice.state.value?.phase)
            advanceTimeBy(if (timeoutOnSubmit) 2001 else 1); runCurrent()
            fixture.assertTimedOut(gateway.mode)
            advanceTimeBy(CAMPUS_WARNING_DURATION_MS); runCurrent()
            assertNull(fixture.notice.state.value)
            assertEquals(gateway.mode, fixture.controller.state.value.mode)
            assertEquals(LoginTaskOutcome.TIMED_OUT, fixture.controller.state.value.outcome)
            assertEquals(1, fixture.credentialReads)
            assertEquals(1, submissions)
            assertEquals(1, fixture.starts.size)
        }
    }

    @Test fun autoReportsTheTimedOutProbeWhenTheOtherEndpointCannotIdentifyTheNetwork() = runTest {
        for (gateway in Gateway.entries) for (otherUnreachable in listOf(false, true)) {
            val fixture = Fixture(backgroundScope, PortalTransport { request ->
                when (request.endpoint) {
                    gateway.status -> { delay(500); throw PortalException(PortalProblem.TIMED_OUT) }
                    gateway.otherStatus -> {
                        if (otherUnreachable) throw PortalException(PortalProblem.CONNECTION)
                        "<html>ordinary WiFi</html>"
                    }
                    else -> error("No credential request expected")
                }
            })
            runCurrent()
            advanceTimeBy(500); runCurrent()
            fixture.assertTimedOut(null)
            assertEquals(0, fixture.credentialReads)
        }
    }

    @Test fun autoDoesNotTurnConnectionFailureRejectionOrInvalidResponseIntoTimeout() = runTest {
        for (gateway in Gateway.entries) for (problem in listOf(
            PortalProblem.CONNECTION, PortalProblem.REJECTED, PortalProblem.RESPONSE, PortalProblem.UNCONFIRMED)) {
            var submissions = 0
            val fixture = Fixture(backgroundScope, PortalTransport { request ->
                when (request.endpoint) {
                    gateway.status -> "{\"result\":0}"
                    gateway.otherStatus -> { delay(200); throw PortalException(PortalProblem.TIMED_OUT) }
                    gateway.login -> { submissions++; throw PortalException(problem) }
                    else -> error("Unexpected credential destination")
                }
            })
            runCurrent()
            advanceTimeBy(200); runCurrent()
            assertEquals(LoginTaskOutcome.FAILED, fixture.controller.state.value.outcome)
            assertEquals(problem.hint, fixture.controller.state.value.message)
            assertNull(fixture.notice.state.value)
            assertEquals(1, fixture.credentialReads)
            assertEquals(1, submissions)
        }
    }

    @Test fun autoDormWaitsForPendingIpv4ProofAfterGatewayTimeout() = runTest {
        var submissions = 0
        val transport = object : PortalTransport {
            override suspend fun execute(request: PortalRequest): String = when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> { delay(500); throw PortalException(PortalProblem.TIMED_OUT) }
                PortalEndpoint.DORM_STATUS -> if (submissions == 0) "{\"result\":0}" else {
                    delay(3600); throw PortalException(PortalProblem.TIMED_OUT)
                }
                PortalEndpoint.DORM_LOGIN -> { submissions++; "{\"result\":1}" }
                else -> error("Unexpected credential destination")
            }
            override suspend fun hasIpv4Internet(): Boolean {
                if (submissions == 0) return false
                delay(3800); return true
            }
        }
        val fixture = Fixture(backgroundScope, transport)
        runCurrent()
        advanceTimeBy(4100); runCurrent()
        assertNull(fixture.controller.state.value.outcome)
        assertEquals(CampusTitlePhase.CONNECTING, fixture.notice.state.value?.phase)
        advanceTimeBy(200); runCurrent()
        assertEquals(LoginTaskOutcome.SUCCESS, fixture.controller.state.value.outcome)
        assertEquals(CampusTitlePhase.CONNECTED, fixture.notice.state.value?.phase)
        assertEquals(1, submissions)
    }

    @Test fun autoDormRechecksInternetBeforePublishingASubmissionTimeout() = runTest {
        var submissions = 0
        val transport = object : PortalTransport {
            override suspend fun execute(request: PortalRequest): String = when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> { delay(500); throw PortalException(PortalProblem.TIMED_OUT) }
                PortalEndpoint.DORM_STATUS -> "{\"result\":0}"
                PortalEndpoint.DORM_LOGIN -> { submissions++; delay(2000); throw PortalException(PortalProblem.TIMED_OUT) }
                else -> error("Unexpected credential destination")
            }
            override suspend fun hasIpv4Internet(): Boolean {
                if (submissions == 0) return false
                delay(1000); return true
            }
        }
        val fixture = Fixture(backgroundScope, transport)
        runCurrent()
        advanceTimeBy(2500); runCurrent()
        assertNull(fixture.controller.state.value.outcome)
        assertEquals(CampusTitlePhase.CONNECTING, fixture.notice.state.value?.phase)
        advanceTimeBy(1000); runCurrent()
        assertEquals(LoginTaskOutcome.SUCCESS, fixture.controller.state.value.outcome)
        assertEquals(CampusTitlePhase.CONNECTED, fixture.notice.state.value?.phase)
        assertEquals(1, submissions)
    }

    @Test fun lostLoginResponseUsesRecognizedGatewayProofWithoutResubmittingCredentials() = runTest {
        for (gateway in Gateway.entries) for (mode in listOf(NetworkMode.AUTO, gateway.mode)) {
            var submissions = 0
            var statusReads = 0
            val transport = object : PortalTransport {
                override suspend fun execute(request: PortalRequest): String = when (request.endpoint) {
                    gateway.otherStatus -> { delay(200); throw PortalException(PortalProblem.CONNECTION) }
                    gateway.status -> {
                        statusReads++
                        if (submissions == 0) "{\"result\":0}" else { delay(100); "{\"result\":1}" }
                    }
                    gateway.login -> { submissions++; delay(500); throw PortalException(PortalProblem.TIMED_OUT) }
                    else -> error("Unexpected credential destination")
                }
                override suspend fun hasIpv4Internet(): Boolean = false
            }
            val fixture = Fixture(backgroundScope, transport, mode)
            runCurrent()
            advanceTimeBy(800); runCurrent()
            assertEquals(LoginTaskOutcome.SUCCESS, fixture.controller.state.value.outcome)
            assertEquals(CampusTitlePhase.CONNECTED, fixture.notice.state.value?.phase)
            assertEquals(2, statusReads)
            assertEquals(1, submissions)
            assertEquals(1, fixture.credentialReads)
        }
    }

    @Test fun unsuccessfulReconciliationPreservesTheSubmissionProblemForEitherGateway() = runTest {
        for (gateway in Gateway.entries) for (submissionProblem in listOf(PortalProblem.TIMED_OUT, PortalProblem.CONNECTION)) {
            for (recheckProblem in listOf(PortalProblem.TIMED_OUT, PortalProblem.CONNECTION, PortalProblem.UNCONFIRMED)) {
                var submissions = 0
                val fixture = Fixture(backgroundScope, PortalTransport { request ->
                    when (request.endpoint) {
                        gateway.otherStatus -> throw PortalException(PortalProblem.CONNECTION)
                        gateway.status -> {
                            if (submissions == 0) "{\"result\":0}"
                            else {
                                delay(200)
                                if (recheckProblem == PortalProblem.UNCONFIRMED) "{\"result\":0}"
                                else throw PortalException(recheckProblem)
                            }
                        }
                        gateway.login -> { submissions++; throw PortalException(submissionProblem) }
                        else -> error("Unexpected credential destination")
                    }
                })
                runCurrent()
                advanceTimeBy(200); runCurrent()
                assertEquals(gateway.mode, fixture.controller.state.value.mode)
                assertEquals(submissionProblem.hint, fixture.controller.state.value.message)
                assertEquals(if (submissionProblem == PortalProblem.TIMED_OUT) LoginTaskOutcome.TIMED_OUT
                    else LoginTaskOutcome.FAILED, fixture.controller.state.value.outcome)
                assertFalse(fixture.controller.state.value.running)
                assertFalse(fixture.controller.state.value.completed)
                assertEquals(if (submissionProblem == PortalProblem.TIMED_OUT) CampusTitlePhase.TIMED_OUT
                    else null, fixture.notice.state.value?.phase)
                assertEquals(1, fixture.credentialReads)
                assertEquals(1, submissions)
                assertEquals(1, fixture.starts.size)
            }
        }
    }

    @Test fun cancellingOrSwitchingWifiDuringReconciliationDiscardsLateGatewayProofAndKeepsTheTaskSlot() = runTest {
        for (gateway in Gateway.entries) for (switchWifi in listOf(false, true)) {
            val finishCleanup = CompletableDeferred<Unit>()
            var submissions = 0
            var rechecking = false
            val fixture = Fixture(backgroundScope, PortalTransport { request ->
                when (request.endpoint) {
                    gateway.otherStatus -> throw PortalException(PortalProblem.CONNECTION)
                    gateway.status -> {
                        if (submissions == 0) "{\"result\":0}"
                        else {
                            rechecking = true
                            withContext(NonCancellable) { finishCleanup.await(); "{\"result\":1}" }
                        }
                    }
                    gateway.login -> { submissions++; throw PortalException(PortalProblem.TIMED_OUT) }
                    else -> error("Unexpected credential destination")
                }
            })
            try {
                runCurrent()
                assertTrue(rechecking)
                if (switchWifi) fixture.controller.wifiChanged(WifiConnection("new-wifi", PortalTransport { error("Unexpected retry") }))
                else fixture.controller.cancel()
                runCurrent()
                fixture.controller.login()
                assertTrue(fixture.controller.state.value.running)
                assertEquals(LoginTaskOutcome.CANCELLED, fixture.controller.state.value.outcome)
                assertNull(fixture.notice.state.value)
                assertEquals(1, fixture.starts.size)
                finishCleanup.complete(Unit)
                runCurrent()
                assertFalse(fixture.controller.state.value.running)
                assertFalse(fixture.controller.state.value.completed)
                assertEquals(LoginTaskOutcome.CANCELLED, fixture.controller.state.value.outcome)
                assertNull(fixture.notice.state.value)
                assertEquals(1, submissions)
                assertEquals(1, fixture.credentialReads)
                assertEquals(1, fixture.starts.size)
            } finally { finishCleanup.complete(Unit); fixture.controller.cancel(); runCurrent() }
        }
    }

    @Test fun actualAuthenticationDeadlineReportsTimeoutBeforeTheServiceDeadline() = runTest {
        val fixture = Fixture(backgroundScope, PortalTransport { awaitCancellation() },
            monotonicClock = MonotonicClock { testScheduler.currentTime })
        runCurrent()
        advanceTimeBy(CAMPUS_AUTH_TIMEOUT_MS - 1); runCurrent()
        assertEquals(CampusTitlePhase.CONNECTING, fixture.notice.state.value?.phase)
        advanceTimeBy(1); runCurrent()
        fixture.assertTimedOut(null)
        assertEquals(0, fixture.credentialReads)
    }

    @Test fun backgroundTimeoutSurvivesTheFirstReturnWithoutAnotherAutomaticSubmission() = runTest {
        for (gateway in Gateway.entries) {
            var submissions = 0
            val transport = PortalTransport { request ->
                when (request.endpoint) {
                    gateway.otherStatus -> throw PortalException(PortalProblem.CONNECTION)
                    gateway.status -> "{\"result\":0}"
                    gateway.login -> { submissions++; delay(200); throw PortalException(PortalProblem.TIMED_OUT) }
                    else -> error("Unexpected credential destination")
                }
            }
            val fixture = Fixture(backgroundScope, transport)
            runCurrent()
            fixture.controller.leaveForeground()
            fixture.notice.setVisible(false)
            advanceTimeBy(200); runCurrent()
            assertFalse(fixture.controller.state.value.running)
            assertEquals(LoginTaskOutcome.TIMED_OUT, fixture.controller.state.value.outcome)
            fixture.controller.serviceStopped(fixture.starts.single())
            fixture.notice.suspendObservation()
            assertNull(fixture.notice.state.value)
            fixture.controller.awaitWifiSnapshot()
            fixture.controller.enterForeground()
            fixture.controller.wifiChanged(WifiConnection("fictional-wifi", transport))
            fixture.notice.resumeObservation(fixture.controller.state.value)
            fixture.notice.setVisible(true)
            runCurrent()
            fixture.assertTimedOut(gateway.mode)
            advanceTimeBy(CAMPUS_WARNING_DURATION_MS); runCurrent()
            assertNull(fixture.notice.state.value)
            assertEquals(LoginTaskOutcome.TIMED_OUT, fixture.controller.state.value.outcome)
            assertEquals(1, fixture.starts.size)
            assertEquals(1, fixture.credentialReads)
            assertEquals(1, submissions)
        }
    }

    @Test fun manuallySelectedGatewayAlsoReportsActualTimeout() = runTest {
        for (gateway in Gateway.entries) {
            val fixture = Fixture(backgroundScope, PortalTransport { request ->
                assertEquals(gateway.status, request.endpoint)
                delay(500); throw PortalException(PortalProblem.TIMED_OUT)
            }, gateway.mode)
            runCurrent()
            advanceTimeBy(500); runCurrent()
            fixture.assertTimedOut(gateway.mode)
            assertEquals(0, fixture.credentialReads)
        }
    }

    @Test fun cancellationAndWifiSwitchDiscardLateAutomaticProbeTimeout() = runTest {
        for (switchWifi in listOf(false, true)) {
            val fixture = Fixture(backgroundScope, PortalTransport {
                withContext(NonCancellable) { delay(500); throw PortalException(PortalProblem.TIMED_OUT) }
            })
            runCurrent()
            if (switchWifi) fixture.controller.wifiChanged(WifiConnection("new-wifi", PortalTransport { error("Unexpected retry") }))
            else fixture.controller.cancel()
            runCurrent()
            assertNull(fixture.notice.state.value)
            advanceTimeBy(500); runCurrent()
            assertEquals(LoginTaskOutcome.CANCELLED, fixture.controller.state.value.outcome)
            assertNull(fixture.notice.state.value)
            assertEquals(0, fixture.credentialReads)
            assertEquals(1, fixture.starts.size)
        }
    }
}
