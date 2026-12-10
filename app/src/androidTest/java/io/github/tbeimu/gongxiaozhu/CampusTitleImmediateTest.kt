package io.github.tbeimu.gongxiaozhu

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.tbeimu.gongxiaozhu.data.AccountDraft
import io.github.tbeimu.gongxiaozhu.data.NetworkMode
import io.github.tbeimu.gongxiaozhu.network.*
import io.github.tbeimu.gongxiaozhu.schedule.*
import io.github.tbeimu.gongxiaozhu.ui.GongXiaoZhuTheme
import io.github.tbeimu.gongxiaozhu.ui.ScheduleScreen
import java.time.LocalDate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CampusTitleImmediateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val monday = LocalDate.of(2026, 11, 2)
    private val running = LoginUiState(running = true, wifiConnected = true, mode = NetworkMode.PUBLIC_WIFI, taskId = "fictional-immediate-task")
    private fun show(notice: CampusConnectionNotice) {
        val identity = ScheduleIdentity("fictional-title-student")
        val week = ScheduleWeek(1, (0L..6L).map { monday.plusDays(it).toString() }, emptyList())
        val state = ScheduleUiState(loading = false, data = ScheduleData(identity = identity,
            complete = SemesterSchedule(identity, ScheduleTerm("2026-2027", "1", 1, 1), listOf(week), 1)))
        compose.setContent { GongXiaoZhuTheme {
            ScheduleScreen(state, Modifier.fillMaxSize(), {}, {}, {}, {}, todayProvider = { monday }, connectionNotice = notice)
        } }
    }

    @Test fun confirmedNoWifiShowsOneShortTitleWithoutStartingAuthentication() = runTest {
        var calls = 0; var reads = 0; var services = 0
        val notice = CampusConnectionNotice(backgroundScope)
        val controller = CampusLoginController(backgroundScope,
            CampusAuthenticator { _, _, _, _ -> calls++; error("must not authenticate") },
            { reads++; null }, { services++ }, {})
        backgroundScope.launch { controller.state.collect(notice::update) }
        show(notice)
        compose.runOnUiThread {
            controller.enterForeground(); controller.configure(true, true, NetworkMode.AUTO, "fictional-account")
        }
        runCurrent(); compose.waitForIdle()
        compose.onNodeWithTag("schedule_week_title").assertTextContains("第 1 周")
        val bounds = compose.onNodeWithTag("week_grid_1").fetchSemanticsNode().boundsInRoot
        compose.runOnUiThread { controller.wifiChanged(null) }
        runCurrent(); compose.waitForIdle()
        compose.onNodeWithTag("schedule_week_title").assertTextContains("未连接WiFi")
        compose.onNodeWithText("正在登录校园网").assertDoesNotExist()
        compose.runOnUiThread { repeat(3) { controller.login() } }
        runCurrent(); compose.waitForIdle()
        assertEquals(0, services); assertEquals(0, calls); assertEquals(0, reads)
        advanceTimeBy(1000); runCurrent(); compose.waitForIdle()
        compose.onNodeWithTag("schedule_week_title").assertTextContains("第 1 周")
        assertEquals(bounds, compose.onNodeWithTag("week_grid_1").fetchSemanticsNode().boundsInRoot)
        advanceTimeBy(5000); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
    }

    @Test fun successReplacesConnectingInOneFrameAndPreventsTheScheduledTimeout() = runTest {
        val notice = CampusConnectionNotice(backgroundScope)
        show(notice)
        compose.runOnUiThread { notice.update(running) }; runCurrent()
        compose.onNodeWithText("正在登录校园网").assertIsDisplayed()
        advanceTimeBy(3499); runCurrent()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { notice.update(running.copy(completed = true, outcome = LoginTaskOutcome.SUCCESS)) }
        compose.mainClock.advanceTimeByFrame(); compose.waitForIdle(); runCurrent()
        compose.onNodeWithText("校园网已连接").assertIsDisplayed()
        compose.onNodeWithText("正在登录校园网").assertDoesNotExist()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        advanceTimeBy(1); runCurrent(); compose.mainClock.advanceTimeByFrame(); compose.waitForIdle()
        compose.onNodeWithText("校园网已连接").assertIsDisplayed()
        advanceTimeBy(1999); runCurrent(); compose.mainClock.advanceTimeByFrame(); compose.waitForIdle()
        compose.onNodeWithTag("schedule_week_title").assertTextContains("第 1 周")
        compose.mainClock.autoAdvance = true
    }

    @Test fun timeoutStartsAt3500AndSuccessImmediatelyInterruptsItWithoutAWeekFlash() = runTest {
        val notice = CampusConnectionNotice(backgroundScope)
        show(notice)
        compose.runOnUiThread { notice.update(running) }; runCurrent()
        advanceTimeBy(3499); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("正在登录校园网").assertIsDisplayed()
        advanceTimeBy(1); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("登录超时").assertIsDisplayed()
        advanceTimeBy(100); runCurrent()
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { notice.update(running.copy(completed = true, outcome = LoginTaskOutcome.SUCCESS)) }
        runCurrent(); compose.mainClock.advanceTimeByFrame(); compose.waitForIdle()
        compose.onNodeWithText("校园网已连接").assertIsDisplayed()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        compose.onNodeWithText("正在登录校园网").assertDoesNotExist()
        compose.onNodeWithText("第 1 周").assertDoesNotExist()
        advanceTimeBy(900); runCurrent(); compose.mainClock.advanceTimeByFrame(); compose.waitForIdle()
        compose.onNodeWithText("校园网已连接").assertIsDisplayed()
        advanceTimeBy(1100); runCurrent(); compose.mainClock.advanceTimeByFrame(); compose.waitForIdle()
        compose.onNodeWithTag("schedule_week_title").assertTextContains("第 1 周")
        compose.mainClock.autoAdvance = true
    }

    @Test fun confirmedGatewayUpdatesTheActualTitleBeforeSlowProbeCleanup() = runTest {
        var cleaned = false
        val starts = mutableListOf<String>()
        val transport = object : PortalTransport {
            override suspend fun execute(request: PortalRequest): String = when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> try { awaitCancellation() } finally {
                    withContext(NonCancellable) { delay(3600); cleaned = true }
                }
                PortalEndpoint.DORM_STATUS -> { delay(200); "{\"result\":1}" }
                else -> error("No credential submission expected")
            }
            override suspend fun hasIpv4Internet(): Boolean = error("The gateway already confirms authentication")
        }
        val controller = CampusLoginController(backgroundScope, CampusLogin(), { error("Must not read credentials") }, starts::add, {})
        val notice = CampusConnectionNotice(backgroundScope)
        backgroundScope.launch { controller.state.collect(notice::update) }
        show(notice)
        compose.runOnUiThread {
            controller.configure(true, false, NetworkMode.AUTO, "fictional-title-account")
            controller.wifiChanged(WifiConnection("fictional-title-wifi", transport))
            controller.enterForeground(); controller.login(); check(controller.serviceStarted(starts.single()))
        }
        runCurrent(); compose.waitForIdle()
        advanceTimeBy(200); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("校园网已连接").assertIsDisplayed()
        compose.onNodeWithText("正在登录校园网").assertDoesNotExist()
        assertTrue(controller.state.value.running); assertTrue(controller.state.value.completed); assertFalse(cleaned)
        advanceTimeBy(2000); runCurrent(); compose.waitForIdle()
        compose.onNodeWithTag("schedule_week_title").assertTextContains("第 1 周")
        advanceTimeBy(1300); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        assertTrue(controller.state.value.running)
        advanceTimeBy(300); runCurrent(); compose.waitForIdle()
        assertTrue(cleaned); assertFalse(controller.state.value.running); assertTrue(controller.state.value.completed)
        compose.onNodeWithText("校园网已连接").assertDoesNotExist()
        compose.onNodeWithTag("schedule_week_title").assertTextContains("第 1 周")
    }

    @Test fun automaticDormVerificationAfterOtherPortalTimeoutGoesDirectlyToConnected() = runTest {
        var statusReads = 0; var internetChecks = 0; var submissions = 0
        val starts = mutableListOf<String>()
        val transport = object : PortalTransport {
            override suspend fun execute(request: PortalRequest): String = when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> { delay(500); throw PortalException(PortalProblem.TIMED_OUT) }
                PortalEndpoint.DORM_STATUS -> if (++statusReads == 1) "{\"result\":0}" else awaitCancellation()
                PortalEndpoint.DORM_LOGIN -> { submissions++; "{\"result\":1}" }
                else -> error("Unexpected credential destination")
            }
            override suspend fun hasIpv4Internet(): Boolean {
                if (++internetChecks == 1) return false
                delay(3800); return true
            }
        }
        val controller = CampusLoginController(backgroundScope, CampusLogin(), {
            AccountDraft(label = "虚构账号", username = "fictional-dorm", password = "{{SECRET_ub780mxn}}")
        }, starts::add, {})
        val notice = CampusConnectionNotice(backgroundScope)
        backgroundScope.launch { controller.state.collect(notice::update) }
        show(notice)
        val original = compose.onNodeWithTag("week_grid_1").fetchSemanticsNode().boundsInRoot
        compose.runOnUiThread {
            controller.configure(true, true, NetworkMode.AUTO, "fictional-title-account")
            controller.wifiChanged(WifiConnection("fictional-title-wifi", transport))
            controller.enterForeground(); check(controller.serviceStarted(starts.single()))
        }
        runCurrent(); compose.waitForIdle()
        advanceTimeBy(3500); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("正在登录校园网").assertIsDisplayed()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        advanceTimeBy(800); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("校园网已连接").assertIsDisplayed()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        assertEquals(original, compose.onNodeWithTag("week_grid_1").fetchSemanticsNode().boundsInRoot)
        assertEquals(1, submissions)
    }

    @Test fun automaticPublicLoginAfterSlowDormRecognitionGoesDirectlyToConnected() = runTest {
        var submissions = 0
        val starts = mutableListOf<String>()
        val transport = PortalTransport { request ->
            when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> if (submissions == 0) "{\"result\":0}" else "{\"result\":1}"
                PortalEndpoint.DORM_STATUS -> { delay(8000); throw PortalException(PortalProblem.TIMED_OUT) }
                PortalEndpoint.PUBLIC_LOGIN -> { submissions++; delay(200); "{\"result\":1}" }
                else -> error("Unexpected credential destination")
            }
        }
        val controller = CampusLoginController(backgroundScope, CampusLogin(), {
            AccountDraft(label = "虚构账号", username = "fictional-public", password = "fictional-review-password")
        }, starts::add, {})
        val notice = CampusConnectionNotice(backgroundScope)
        backgroundScope.launch { controller.state.collect(notice::update) }
        show(notice)
        val original = compose.onNodeWithTag("week_grid_1").fetchSemanticsNode().boundsInRoot
        compose.runOnUiThread {
            controller.configure(true, true, NetworkMode.AUTO, "fictional-title-account")
            controller.wifiChanged(WifiConnection("fictional-title-wifi", transport))
            controller.enterForeground(); check(controller.serviceStarted(starts.single()))
        }
        runCurrent(); compose.waitForIdle()
        advanceTimeBy(8000); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("正在登录校园网").assertIsDisplayed()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        advanceTimeBy(200); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("校园网已连接").assertIsDisplayed()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        assertEquals(original, compose.onNodeWithTag("week_grid_1").fetchSemanticsNode().boundsInRoot)
        assertEquals(1, submissions)
    }

    @Test fun automaticDormLostLoginReplyUsesConfirmedGatewayBeforeShowingTimeout() = runTest {
        var submissions = 0
        val starts = mutableListOf<String>()
        val transport = PortalTransport { request ->
            when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> { delay(500); throw PortalException(PortalProblem.TIMED_OUT) }
                PortalEndpoint.DORM_STATUS -> if (submissions == 0) "{\"result\":0}" else {
                    delay(100); "{\"result\":1}"
                }
                PortalEndpoint.DORM_LOGIN -> { submissions++; delay(4000); throw PortalException(PortalProblem.TIMED_OUT) }
                else -> error("Unexpected credential destination")
            }
        }
        val controller = CampusLoginController(backgroundScope, CampusLogin(), {
            AccountDraft(label = "虚构账号", username = "fictional-dorm", password = "fictional-review-password")
        }, starts::add, {})
        val notice = CampusConnectionNotice(backgroundScope)
        backgroundScope.launch { controller.state.collect(notice::update) }
        show(notice)
        compose.runOnUiThread {
            controller.configure(true, true, NetworkMode.AUTO, "fictional-title-account")
            controller.wifiChanged(WifiConnection("fictional-title-wifi", transport))
            controller.enterForeground(); check(controller.serviceStarted(starts.single()))
        }
        runCurrent(); compose.waitForIdle()
        advanceTimeBy(4500); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("正在登录校园网").assertIsDisplayed()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        advanceTimeBy(100); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("校园网已连接").assertIsDisplayed()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        assertEquals(LoginTaskOutcome.SUCCESS, controller.state.value.outcome)
        assertEquals(1, submissions)
    }

    @Test fun automaticPublicVerificationTimeoutShowsTheScheduleWarning() = checkAutomaticTimeout(
        PortalEndpoint.PUBLIC_STATUS, PortalEndpoint.DORM_STATUS, PortalEndpoint.PUBLIC_LOGIN, NetworkMode.PUBLIC_WIFI)

    @Test fun automaticDormVerificationTimeoutShowsTheScheduleWarning() = checkAutomaticTimeout(
        PortalEndpoint.DORM_STATUS, PortalEndpoint.PUBLIC_STATUS, PortalEndpoint.DORM_LOGIN, NetworkMode.DORM_WIFI)

    @Test fun automaticRecognitionTimeoutDisplaysTheWarningBeforeRestoringTheWeek() = runTest {
        val starts = mutableListOf<String>()
        val transport = PortalTransport { request ->
            check(request.endpoint in listOf(PortalEndpoint.PUBLIC_STATUS, PortalEndpoint.DORM_STATUS))
            delay(8000); throw PortalException(PortalProblem.TIMED_OUT)
        }
        val controller = CampusLoginController(backgroundScope, CampusLogin(), { error("No credential reads expected") }, starts::add, {})
        val notice = CampusConnectionNotice(backgroundScope)
        backgroundScope.launch { controller.state.collect(notice::update) }
        show(notice)
        compose.runOnUiThread {
            controller.configure(true, true, NetworkMode.AUTO, "fictional-title-account")
            controller.wifiChanged(WifiConnection("fictional-title-wifi", transport))
            controller.enterForeground(); check(controller.serviceStarted(starts.single()))
        }
        runCurrent(); compose.waitForIdle()
        advanceTimeBy(7999); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("正在登录校园网").assertIsDisplayed()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        advanceTimeBy(1); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("登录超时").assertIsDisplayed()
        assertEquals(LoginTaskOutcome.TIMED_OUT, controller.state.value.outcome)
        assertNull(controller.state.value.mode)
        advanceTimeBy(1000); runCurrent(); compose.waitForIdle()
        compose.onNodeWithTag("schedule_week_title").assertTextContains("第 1 周")
        advanceTimeBy(5000); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        assertEquals(1, starts.size)
    }

    private fun checkAutomaticTimeout(status: PortalEndpoint, other: PortalEndpoint, login: PortalEndpoint, mode: NetworkMode) = runTest {
        var submissions = 0
        val starts = mutableListOf<String>()
        val transport = PortalTransport { request ->
            when (request.endpoint) {
                status -> if (submissions == 0) "{\"result\":0}" else {
                    delay(2000); throw PortalException(PortalProblem.TIMED_OUT)
                }
                other -> { delay(500); throw PortalException(PortalProblem.TIMED_OUT) }
                login -> { submissions++; "{\"result\":1}" }
                else -> error("Unexpected credential destination")
            }
        }
        val controller = CampusLoginController(backgroundScope, CampusLogin(), {
            AccountDraft(label = "虚构账号", username = "fictional-auto", password = "fictional-auto-password")
        }, starts::add, {})
        val notice = CampusConnectionNotice(backgroundScope)
        backgroundScope.launch { controller.state.collect(notice::update) }
        show(notice)
        val original = compose.onNodeWithTag("week_grid_1").fetchSemanticsNode().boundsInRoot
        compose.runOnUiThread {
            controller.configure(true, true, NetworkMode.AUTO, "fictional-title-account")
            controller.wifiChanged(WifiConnection("fictional-title-wifi", transport))
            controller.enterForeground(); check(controller.serviceStarted(starts.single()))
        }
        runCurrent(); compose.waitForIdle()
        advanceTimeBy(2499); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("正在登录校园网").assertIsDisplayed()
        compose.onNodeWithText("登录超时").assertDoesNotExist()
        advanceTimeBy(1); runCurrent(); compose.waitForIdle()
        compose.onNodeWithText("登录超时").assertIsDisplayed()
        compose.onNodeWithText("校园网已连接").assertDoesNotExist()
        assertEquals(LoginTaskOutcome.TIMED_OUT, controller.state.value.outcome)
        assertEquals(mode, controller.state.value.mode)
        assertEquals(original, compose.onNodeWithTag("week_grid_1").fetchSemanticsNode().boundsInRoot)
        advanceTimeBy(1000); runCurrent(); compose.waitForIdle()
        compose.onNodeWithTag("schedule_week_title").assertTextContains("第 1 周")
        assertEquals(1, submissions)
    }
}
