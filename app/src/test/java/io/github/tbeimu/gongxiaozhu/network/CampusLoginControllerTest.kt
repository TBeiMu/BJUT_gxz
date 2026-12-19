package io.github.tbeimu.gongxiaozhu.network

import io.github.tbeimu.gongxiaozhu.data.AccountDraft
import io.github.tbeimu.gongxiaozhu.data.NetworkMode
import io.github.tbeimu.gongxiaozhu.data.VaultUnavailableException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CampusLoginControllerTest {
    private val wifi = WifiConnection("wifi-1", PortalTransport { "" })
    private val secondWifi = WifiConnection("wifi-2", PortalTransport { "" })
    private class Fixture(scope: CoroutineScope, authenticator: CampusAuthenticator,
        credentials: suspend (String?) -> AccountDraft? = { null },
        monotonicClock: MonotonicClock = SystemMonotonicClock) {
        val starts = mutableListOf<String>()
        var blocked = false
        val controller = CampusLoginController(scope, authenticator, credentials, { starts += it }, { blocked = true }, monotonicClock)
        fun start(): String = starts.last().also { check(controller.serviceStarted(it)) }
        fun ready(wifi: WifiConnection, automatic: Boolean = true, mode: NetworkMode = NetworkMode.AUTO) {
            controller.configure(true, automatic, mode, "demo-1")
            controller.wifiChanged(wifi)
            controller.enterForeground()
        }
    }

    @Test fun deadlineUsesFifteenSecondWorkWindowAndEightSecondCleanupBudget() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val deadline = CampusLoginDeadline.start(clock)

        assertEquals(15_000L, deadline.remainingWorkMillis(Long.MAX_VALUE))
        assertEquals(23_000L, deadline.remainingTaskMillis())

        advanceTimeBy(15_000L)
        assertEquals(0L, deadline.remainingWorkMillis(Long.MAX_VALUE))
        assertEquals(8_000L, deadline.remainingTaskMillis())

        advanceTimeBy(8_000L)
        assertEquals(0L, deadline.remainingTaskMillis())
    }

    @Test fun waitsForWifiAndServiceBeforeMakingAnyRequests() = runTest {
        var calls = 0
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> calls++; LoginResult("完成") })
        f.controller.enterForeground(); f.controller.configure(true, true, NetworkMode.AUTO, "demo")
        runCurrent(); assertTrue(f.starts.isEmpty())
        f.controller.wifiChanged(wifi); runCurrent()
        assertEquals(1, f.starts.size); assertEquals(0, calls)
        assertFalse(f.controller.serviceStarted("stale"))
        f.start(); runCurrent(); assertEquals(1, calls)
    }

    @Test fun controllerAndAuthenticatorShareTheSameAbsoluteTaskDeadline() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val starts = mutableListOf<String>()
        val finish = CompletableDeferred<LoginResult>()
        var authDeadline: CampusLoginDeadline? = null
        val controller = CampusLoginController(backgroundScope,
            CampusAuthenticator { _, _, _, progress -> authDeadline = progress.deadline(); finish.await() },
            { null }, { starts += it }, {}, clock)
        controller.configure(true, false, NetworkMode.DORM_WIFI, "demo")
        controller.wifiChanged(wifi)
        controller.enterForeground()
        controller.login()
        runCurrent()

        val id = starts.single()
        assertEquals(LOGIN_TASK_TIMEOUT_MS, controller.remainingTaskMillis(id))
        assertTrue(controller.serviceStarted(id))
        runCurrent()
        val deadline = requireNotNull(authDeadline)
        assertEquals(controller.remainingTaskMillis(id), deadline.remainingTaskMillis())

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(LOGIN_TASK_TIMEOUT_MS - 5_000, controller.remainingTaskMillis(id))
        assertEquals(controller.remainingTaskMillis(id), deadline.remainingTaskMillis())
        finish.complete(LoginResult("完成", completed = true))
        runCurrent()
    }

    @Test fun confirmedNoWifiNeverStartsServiceReadsCredentialsOrAuthenticates() = runTest {
        var calls = 0; var reads = 0
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> calls++; error("must not authenticate") },
            credentials = { reads++; null })
        val notice = CampusConnectionNotice(backgroundScope)
        notice.setVisible(true)
        backgroundScope.launch { f.controller.state.collect(notice::update) }
        f.controller.enterForeground(); f.controller.configure(true, true, NetworkMode.AUTO, "demo")
        runCurrent(); assertNull(notice.state.value)
        f.controller.wifiChanged(null); runCurrent()
        assertEquals(CampusTitlePhase.NO_WIFI, notice.state.value?.phase)
        repeat(3) { f.controller.login() }; runCurrent()
        assertTrue(f.starts.isEmpty()); assertEquals(0, calls); assertEquals(0, reads)
        assertTrue(f.controller.state.value.wifiSnapshotKnown)
        assertFalse(f.controller.state.value.running)
    }

    @Test fun sameWifiSnapshotDoesNotCancelRunningTaskButDisconnectImmediatelyClearsTitle() = runTest {
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> awaitCancellation() })
        val notice = CampusConnectionNotice(backgroundScope)
        notice.setVisible(true)
        backgroundScope.launch { f.controller.state.collect(notice::update) }
        f.ready(wifi); f.start(); runCurrent()
        f.controller.awaitWifiSnapshot(); f.controller.wifiChanged(wifi); runCurrent()
        assertTrue(f.controller.state.value.running)
        assertEquals(CampusTitlePhase.CONNECTING, notice.state.value?.phase)
        f.controller.wifiChanged(null); runCurrent()
        assertEquals(CampusTitlePhase.NO_WIFI, notice.state.value?.phase)
        assertEquals(1, f.starts.size)
    }

    @Test fun backgroundAndReturnReuseRunningAttemptWithoutSecondSubmission() = runTest {
        var calls = 0
        val result = CompletableDeferred<LoginResult>()
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> calls++; result.await() })
        f.ready(wifi); val id = f.start(); runCurrent()
        f.controller.leaveForeground(); f.controller.enterForeground(); runCurrent()
        assertEquals(1, calls); assertEquals(id, f.controller.state.value.taskId)
        result.complete(LoginResult("已联网", completed = true)); runCurrent()
        assertTrue(f.controller.state.value.completed); assertEquals(1, f.starts.size)
        assertEquals(LoginTaskOutcome.SUCCESS, f.controller.state.value.outcome)
    }

    @Test fun firstReturnConsumesBackgroundResultWithoutRetryingFailure() = runTest {
        val result = CompletableDeferred<LoginResult>()
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> result.await() })
        f.ready(wifi); val id = f.start(); runCurrent()
        f.controller.leaveForeground(); result.complete(LoginResult("失败")); runCurrent()
        f.controller.serviceStopped(id)
        f.controller.enterForeground(); runCurrent()
        assertEquals("失败", f.controller.state.value.message); assertEquals(1, f.starts.size)
        assertEquals(LoginTaskOutcome.FAILED, f.controller.state.value.outcome)
        f.controller.login(); assertEquals(2, f.starts.size)
    }

    @Test fun cancellationWaitsForCleanupAndDiscardsLateResultAndProgress() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, progress ->
            try { awaitCancellation() } finally {
                withContext(NonCancellable) { cleanup.await(); progress("过期内容") }
            }
        })
        f.ready(wifi); val id = f.start(); runCurrent()
        f.controller.cancel(id); runCurrent(); f.controller.login()
        assertTrue(f.controller.state.value.running); assertEquals(1, f.starts.size)
        assertEquals(LoginTaskOutcome.CANCELLED, f.controller.state.value.outcome)
        cleanup.complete(Unit); runCurrent(); f.controller.serviceStopped(id)
        assertFalse(f.controller.state.value.running); assertFalse(f.controller.state.value.message.contains("过期"))
        f.controller.login(); assertEquals(2, f.starts.size)
    }

    @Test fun wifiSwitchCancelsAndDoesNotAutomaticallyRestart() = runTest {
        var cancelled = false
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> try { awaitCancellation() } finally { cancelled = true } })
        f.ready(wifi); f.start(); runCurrent()
        f.controller.leaveForeground(); f.controller.wifiChanged(secondWifi); runCurrent()
        assertTrue(cancelled); assertFalse(f.controller.state.value.completed)
        f.controller.enterForeground(); runCurrent(); assertEquals(1, f.starts.size)
    }

    @Test fun duplicateStartsAndOldCancellationCannotAffectNewTask() = runTest {
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> awaitCancellation() })
        f.ready(wifi); val old = f.start(); runCurrent()
        assertFalse(f.controller.serviceStarted(old)); repeat(5) { f.controller.login() }
        f.controller.cancel(old); runCurrent()
        f.controller.login(); assertEquals(1, f.starts.size) // Wait for the old Service.onDestroy.
        f.controller.serviceStopped(old); f.controller.login(); val next = f.start(); runCurrent()
        f.controller.cancel(old); f.controller.serviceStopped(old); runCurrent()
        assertEquals(next, f.controller.state.value.taskId); assertTrue(f.controller.state.value.running)
    }

    @Test fun taskTimeoutAlsoBoundsMissingServiceStartup() = runTest {
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> error("no request before service") },
            monotonicClock = MonotonicClock { testScheduler.currentTime })
        f.ready(wifi); runCurrent(); advanceTimeBy(LOGIN_TASK_TIMEOUT_MS); runCurrent()
        assertFalse(f.controller.state.value.running)
        assertTrue(f.controller.state.value.message.contains("超时"))
        assertEquals(LoginTaskOutcome.TIMED_OUT, f.controller.state.value.outcome)
        assertFalse(f.controller.serviceStarted(f.starts.single()))
    }

    @Test fun authenticationHardDeadlineStopsRunningTask() = runTest {
        var cancelled = false
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> try { awaitCancellation() } finally { cancelled = true } },
            monotonicClock = MonotonicClock { testScheduler.currentTime })
        f.ready(wifi); f.start(); runCurrent(); advanceTimeBy(LOGIN_TASK_TIMEOUT_MS); runCurrent()
        assertTrue(cancelled); assertFalse(f.controller.state.value.running)
    }

    @Test fun offlineRequestPreventsAutomaticAuthenticationButAllowsLaterManualLogin() = runTest {
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> awaitCancellation() })
        f.ready(wifi); val id = f.start(); runCurrent()
        f.controller.deviceOfflineRequested(); runCurrent(); f.controller.serviceStopped(id)
        f.controller.wifiChanged(secondWifi); runCurrent(); assertEquals(1, f.starts.size)
        f.controller.login(); assertEquals(2, f.starts.size)
    }

    @Test fun changingDefaultOnlyAffectsNextAttemptButEditingSelectedAccountCancels() = runTest {
        val gate = CompletableDeferred<Unit>()
        val reads = mutableListOf<String?>()
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, credentials, _ -> gate.await(); credentials(); awaitCancellation() },
            credentials = { reads += it; null })
        f.ready(wifi); f.start(); runCurrent()
        f.controller.configure(true, true, NetworkMode.AUTO, "demo-2")
        gate.complete(Unit); runCurrent(); assertEquals(listOf("demo-1"), reads)
        f.controller.accountWillChange("demo-2"); runCurrent(); assertTrue(f.controller.state.value.running)
        f.controller.accountWillChange("demo-1"); runCurrent(); assertFalse(f.controller.state.value.running)
    }

    @Test fun unavailableStorageStopsWithoutLeakingPayload() = runTest {
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, credentials, _ -> credentials(); error("unreachable") },
            credentials = { throw VaultUnavailableException() })
        f.ready(wifi); f.start(); runCurrent()
        assertTrue(f.blocked); assertFalse(f.controller.state.value.running)
        assertEquals(LoginTaskOutcome.FAILED, f.controller.state.value.outcome)
        assertEquals("账号存储不可用，认证已停止", f.controller.state.value.message)
    }

    @Test fun restoredControllerRejectsOldIntentAndDisabledAutomaticDoesNotStart() = runTest {
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> error("must not run") })
        f.ready(wifi, false); runCurrent()
        assertTrue(f.starts.isEmpty()); assertFalse(f.controller.serviceStarted("old-process-id"))
    }

    @Test fun newUiWaitsForReloadedAccountConfigurationWithoutCancellingExistingTask() = runTest {
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> awaitCancellation() })
        f.ready(wifi); val id = f.start(); runCurrent()
        f.controller.awaitAccountReadiness()
        assertTrue(f.controller.state.value.running)
        f.controller.cancel(id); runCurrent(); f.controller.serviceStopped(id)
        f.controller.leaveForeground(); f.controller.enterForeground(); runCurrent()
        assertEquals(1, f.starts.size)
        f.controller.configure(true, false, NetworkMode.AUTO, "demo-2")
        runCurrent(); assertEquals(1, f.starts.size)
    }

    @Test fun failedServiceStartCanBeRetriedManually() = runTest {
        val controller = CampusLoginController(backgroundScope, CampusAuthenticator { _, _, _, _ -> error("no request") },
            { null }, { throw IllegalStateException("secret platform error") }, {})
        controller.configure(true, true, NetworkMode.AUTO, "demo")
        controller.wifiChanged(wifi); controller.enterForeground(); runCurrent()
        assertFalse(controller.state.value.running); assertFalse(controller.state.value.message.contains("secret"))
    }

    @Test fun slowTitleDoesNotCancelAuthenticationOrSubmitAgainAndLateSuccessIsShown() = runTest {
        var calls = 0
        val result = CompletableDeferred<LoginResult>()
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> calls++; result.await() })
        val notice = CampusConnectionNotice(backgroundScope)
        notice.setVisible(true)
        backgroundScope.launch { f.controller.state.collect { notice.update(it) } }
        f.ready(wifi, mode = NetworkMode.PUBLIC_WIFI); f.start(); runCurrent()
        advanceTimeBy(CAMPUS_TITLE_WAIT_MS); runCurrent()
        assertEquals(CampusTitlePhase.TIMED_OUT, notice.state.value?.phase)
        assertTrue(f.controller.state.value.running); assertEquals(1, calls)
        advanceTimeBy(2500); runCurrent()
        assertNull(notice.state.value)
        assertTrue(f.controller.state.value.running); assertEquals(1, calls)
        result.complete(LoginResult("虚构延迟成功", completed = true)); runCurrent()
        assertEquals(CampusTitlePhase.CONNECTED, notice.state.value?.phase)
        assertTrue(f.controller.state.value.completed); assertEquals(1, calls)
    }

    @Test fun fastDormConnectionShowsSuccessWithoutReplayingSlowPublicTimeout() = runTest {
        var publicCancelled = false
        val transport = object : PortalTransport {
            override suspend fun execute(request: PortalRequest): String = when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> try {
                    kotlinx.coroutines.delay(5000); throw PortalException(PortalProblem.CONNECTION)
                } finally { publicCancelled = true }
                PortalEndpoint.DORM_STATUS -> { kotlinx.coroutines.delay(200); "{\"result\":1}" }
                else -> error("No credential submission expected")
            }
            override suspend fun hasIpv4Internet(): Boolean = error("Authenticated status is sufficient")
        }
        val f = Fixture(backgroundScope, CampusLogin(), credentials = { error("Must not read credentials") })
        val notice = CampusConnectionNotice(backgroundScope)
        val phases = mutableListOf<CampusTitlePhase?>()
        notice.setVisible(true)
        backgroundScope.launch { f.controller.state.collect(notice::update) }
        backgroundScope.launch { notice.state.collect { phases += it?.phase } }
        f.ready(WifiConnection("fictional-fast-dorm", transport)); f.start(); runCurrent()
        advanceTimeBy(200); runCurrent()
        assertEquals(CampusTitlePhase.CONNECTED, notice.state.value?.phase)
        assertTrue(f.controller.state.value.completed)
        assertTrue(publicCancelled)
        advanceTimeBy(5000); runCurrent()
        assertFalse(phases.contains(CampusTitlePhase.TIMED_OUT))
        assertTrue(f.controller.state.value.completed); assertEquals(1, f.starts.size)
    }

    @Test fun shortTitlesNeverCancelTheTaskAndHardDeadlineDoesNotReplayThem() = runTest {
        var calls = 0
        val f = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> calls++; awaitCancellation() },
            monotonicClock = MonotonicClock { testScheduler.currentTime })
        val notice = CampusConnectionNotice(backgroundScope)
        notice.setVisible(true)
        backgroundScope.launch { f.controller.state.collect { notice.update(it) } }
        f.ready(wifi, mode = NetworkMode.PUBLIC_WIFI); f.start(); runCurrent()
        advanceTimeBy(CAMPUS_TITLE_WAIT_MS); runCurrent()
        assertEquals(CampusTitlePhase.TIMED_OUT, notice.state.value?.phase)
        assertTrue(f.controller.state.value.running); assertNull(f.controller.state.value.outcome)
        advanceTimeBy(1000); runCurrent(); assertNull(notice.state.value)
        assertTrue(f.controller.state.value.running); assertNull(f.controller.state.value.outcome)
        advanceTimeBy(LOGIN_TASK_TIMEOUT_MS - CAMPUS_TITLE_WAIT_MS - CAMPUS_WARNING_DURATION_MS - 1); runCurrent()
        assertTrue(f.controller.state.value.running)
        assertNull(notice.state.value)
        advanceTimeBy(1); runCurrent()
        assertFalse(f.controller.state.value.running)
        assertEquals(LoginTaskOutcome.TIMED_OUT, f.controller.state.value.outcome)
        assertNull(notice.state.value)
        assertEquals(1, calls)
    }

    @Test fun dormTitleShowsTimeoutOnlyWhenTaskActuallyTimesOut() = runTest {
        val fixture = Fixture(backgroundScope, CampusAuthenticator { _, _, _, _ -> awaitCancellation() },
            monotonicClock = MonotonicClock { testScheduler.currentTime })
        val notice = CampusConnectionNotice(backgroundScope)
        notice.setVisible(true)
        backgroundScope.launch { fixture.controller.state.collect(notice::update) }
        fixture.ready(wifi, mode = NetworkMode.DORM_WIFI); fixture.start(); runCurrent()
        advanceTimeBy(CAMPUS_TITLE_WAIT_MS); runCurrent()
        assertEquals(CampusTitlePhase.CONNECTING, notice.state.value?.phase)
        advanceTimeBy(LOGIN_TASK_TIMEOUT_MS - CAMPUS_TITLE_WAIT_MS); runCurrent()
        assertEquals(LoginTaskOutcome.TIMED_OUT, fixture.controller.state.value.outcome)
        assertEquals(CampusTitlePhase.TIMED_OUT, notice.state.value?.phase)
        advanceTimeBy(CAMPUS_WARNING_DURATION_MS); runCurrent()
        assertNull(notice.state.value); assertFalse(fixture.controller.state.value.running)
    }
}
