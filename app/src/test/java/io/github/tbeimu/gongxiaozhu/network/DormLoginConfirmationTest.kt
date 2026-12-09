package io.github.tbeimu.gongxiaozhu.network

import io.github.tbeimu.gongxiaozhu.data.AccountDraft
import io.github.tbeimu.gongxiaozhu.data.NetworkMode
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
class DormLoginConfirmationTest {
    private class Fixture(scope: CoroutineScope, val gatewayOnline: Boolean = false) {
        var statusReads = 0
        var credentialReads = 0
        var submissions = 0
        var internetChecks = 0
        var cleaned = false
        val starts = mutableListOf<String>()
        val transport = object : PortalTransport {
            override suspend fun execute(request: PortalRequest): String = when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> { delay(5000); throw PortalException(PortalProblem.CONNECTION) }
                PortalEndpoint.DORM_STATUS -> {
                    if (++statusReads == 1) "{\"result\":0}"
                    else if (gatewayOnline) { delay(50); "{\"result\":1}" }
                    else try { awaitCancellation() } finally {
                        withContext(NonCancellable) { delay(3600); cleaned = true }
                    }
                }
                PortalEndpoint.DORM_LOGIN -> { submissions++; delay(200); "{\"result\":1}" }
                else -> error("Unexpected credential destination")
            }
            override suspend fun hasIpv4Internet(): Boolean {
                if (++internetChecks == 1) return false
                if (!gatewayOnline) { delay(50); return true }
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) { delay(3600); cleaned = true }
                }
            }
        }
        val controller = CampusLoginController(scope, CampusLogin(), {
            credentialReads++
            AccountDraft(label = "虚构账号", username = "fictional-dorm", password = "offline-fixture")
        }, starts::add, {})
        val notice = CampusConnectionNotice(scope)
        init { scope.launch { controller.state.collect(notice::update) } }
        fun start(mode: NetworkMode = NetworkMode.DORM_WIFI) {
            notice.setVisible(true)
            controller.configure(true, false, mode, "fictional-account")
            controller.wifiChanged(WifiConnection("fictional-dorm-wifi", transport))
            controller.enterForeground(); controller.login()
            check(controller.serviceStarted(starts.single()))
        }
    }

    @Test fun verifiedInternetPublishesSuccessWithoutWaitingForDormStatusTimeout() = runTest {
        val fixture = Fixture(backgroundScope); fixture.start(); runCurrent()
        advanceTimeBy(250); runCurrent()
        assertTrue(fixture.controller.state.value.completed)
        assertEquals(CampusTitlePhase.CONNECTED, fixture.notice.state.value?.phase)
        assertTrue(fixture.controller.state.value.running); assertFalse(fixture.cleaned)
        assertEquals(1, fixture.credentialReads); assertEquals(1, fixture.submissions)
        advanceTimeBy(3250); runCurrent()
        assertNull(fixture.notice.state.value)
        assertTrue(fixture.controller.state.value.completed)
        fixture.controller.login(); runCurrent(); assertEquals(1, fixture.starts.size)
        advanceTimeBy(350); runCurrent()
        assertTrue(fixture.cleaned); assertFalse(fixture.controller.state.value.running)
        assertEquals(LoginTaskOutcome.SUCCESS, fixture.controller.state.value.outcome)
        assertNull(fixture.notice.state.value)
    }

    @Test fun confirmedDormStatusDoesNotWaitForInternetProbeCleanup() = runTest {
        val fixture = Fixture(backgroundScope, gatewayOnline = true); fixture.start(); runCurrent()
        advanceTimeBy(250); runCurrent()
        assertTrue(fixture.controller.state.value.completed)
        assertEquals(CampusTitlePhase.CONNECTED, fixture.notice.state.value?.phase)
        assertTrue(fixture.controller.state.value.running); assertFalse(fixture.cleaned)
        advanceTimeBy(3250); runCurrent(); assertNull(fixture.notice.state.value)
        advanceTimeBy(350); runCurrent()
        assertTrue(fixture.cleaned); assertFalse(fixture.controller.state.value.running)
        assertTrue(fixture.controller.state.value.completed); assertEquals(1, fixture.submissions)
    }

    @Test fun wifiChangeWhilePostLoginRequestsDrainDiscardsOldSuccess() = runTest {
        val fixture = Fixture(backgroundScope); fixture.start(); runCurrent()
        advanceTimeBy(250); runCurrent()
        assertTrue(fixture.controller.state.value.completed)
        fixture.controller.wifiChanged(WifiConnection("fictional-new-wifi", PortalTransport { error("No new request") }))
        runCurrent()
        assertFalse(fixture.controller.state.value.completed); assertNull(fixture.notice.state.value)
        advanceTimeBy(3600); runCurrent()
        assertTrue(fixture.cleaned); assertFalse(fixture.controller.state.value.running)
        assertEquals(LoginTaskOutcome.CANCELLED, fixture.controller.state.value.outcome)
        assertNull(fixture.notice.state.value); assertEquals(1, fixture.submissions)
    }

    @Test fun automaticDormLoginDoesNotFlashTimeoutWhileIdentifyingTheGateway() = runTest {
        val fixture = Fixture(backgroundScope); fixture.start(NetworkMode.AUTO); runCurrent()
        advanceTimeBy(CAMPUS_TITLE_WAIT_MS); runCurrent()
        assertEquals(CampusTitlePhase.CONNECTING, fixture.notice.state.value?.phase)
        assertEquals(0, fixture.credentialReads); assertEquals(0, fixture.submissions)
        advanceTimeBy(1750); runCurrent()
        assertEquals(CampusTitlePhase.CONNECTED, fixture.notice.state.value?.phase)
        assertEquals(NetworkMode.DORM_WIFI, fixture.controller.state.value.mode)
        assertEquals(1, fixture.submissions); assertEquals(2, fixture.internetChecks)
        advanceTimeBy(3600); runCurrent()
        assertFalse(fixture.controller.state.value.running); assertTrue(fixture.cleaned); assertNull(fixture.notice.state.value)
    }
}
