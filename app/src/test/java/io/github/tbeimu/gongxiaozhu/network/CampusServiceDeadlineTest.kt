package io.github.tbeimu.gongxiaozhu.network

import io.github.tbeimu.gongxiaozhu.data.NetworkMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
@OptIn(ExperimentalCoroutinesApi::class)
class CampusServiceDeadlineTest {
    @Test fun platformDeadlinePublishesTimeoutBeforeCleanupAndServiceDestruction() = checkDeadline(false)

    @Test fun platformDeadlinePreservesConnectionAlreadyConfirmedBeforeCleanup() = checkDeadline(true)

    @Test fun backgroundDeadlineResultIsShownOnFirstReturnWithoutAutomaticRetry() {
        for (mode in listOf(NetworkMode.PUBLIC_WIFI, NetworkMode.DORM_WIFI)) {
            for (confirmed in listOf(false, true)) checkDeadline(confirmed, mode, background = true)
        }
    }

    @Test fun deadlineResultStillAllowsUserNetworkAccountAndModeInvalidation() {
        val invalidations = listOf<(CampusLoginController) -> Unit>(
            { it.cancel() },
            { it.wifiChanged(WifiConnection("new-wifi", PortalTransport { error("Unexpected retry") })) },
            { it.accountWillChange("fictional-account") },
            { it.configure(true, true, NetworkMode.PUBLIC_WIFI, "fictional-account") },
        )
        for (mode in listOf(NetworkMode.PUBLIC_WIFI, NetworkMode.DORM_WIFI)) {
            for (confirmed in listOf(false, true)) for (invalidate in invalidations) {
                checkDeadline(confirmed, mode, invalidate = invalidate)
            }
        }
    }

    private fun checkDeadline(confirmed: Boolean, mode: NetworkMode = NetworkMode.DORM_WIFI,
        background: Boolean = false, invalidate: ((CampusLoginController) -> Unit)? = null) = runTest {
        val finishCleanup = CompletableDeferred<Unit>()
        val starts = mutableListOf<String>()
        lateinit var callback: LoginProgress
        val controller = CampusLoginController(backgroundScope, CampusAuthenticator { _, _, _, progress ->
            callback = progress
            progress.modeIdentified(mode)
            if (confirmed) progress.confirmed(LoginResult("虚构已确认连接", mode, completed = true))
            try { awaitCancellation() } finally { withContext(NonCancellable) { finishCleanup.await() } }
        }, { error("No credential request expected") }, starts::add, {})
        val notice = CampusConnectionNotice(backgroundScope).apply { setVisible(true) }
        backgroundScope.launch { controller.state.collect(notice::update) }
        controller.configure(true, true, NetworkMode.AUTO, "fictional-account")
        val wifi = WifiConnection("fictional-wifi", PortalTransport { error("No request expected") })
        controller.wifiChanged(wifi)
        controller.enterForeground()
        check(controller.serviceStarted(starts.single()))
        if (background) { controller.leaveForeground(); notice.setVisible(false) }
        runCurrent()
        val service = Robolectric.buildService(CampusLoginService::class.java).get()
        CampusLoginService::class.java.getDeclaredField("controller").apply { isAccessible = true }.set(service, controller)
        CampusLoginService::class.java.getDeclaredField("ownedId").apply { isAccessible = true }.set(service, starts.single())
        try {
            service.onTimeout(1)
            runCurrent()
            assertTrue(controller.state.value.running)
            assertEquals(if (confirmed) LoginTaskOutcome.SUCCESS else LoginTaskOutcome.TIMED_OUT, controller.state.value.outcome)
            assertEquals(if (confirmed) CampusTitlePhase.CONNECTED else CampusTitlePhase.TIMED_OUT, notice.state.value?.phase)
            callback("过期进度")
            callback.confirmed(LoginResult("过期成功", completed = true))
            runCurrent()
            assertEquals(if (confirmed) LoginTaskOutcome.SUCCESS else LoginTaskOutcome.TIMED_OUT, controller.state.value.outcome)
            assertFalse(controller.state.value.message.startsWith("过期"))
            service.onDestroy()
            if (invalidate != null) {
                invalidate(controller)
                runCurrent()
                assertEquals(LoginTaskOutcome.CANCELLED, controller.state.value.outcome)
                assertFalse(controller.state.value.completed)
                assertNull(notice.state.value)
                callback.confirmed(LoginResult("过期成功", mode, completed = true))
                controller.serviceTimedOut(starts.single())
                runCurrent()
                assertEquals(LoginTaskOutcome.CANCELLED, controller.state.value.outcome)
                assertFalse(controller.state.value.completed)
            }
            controller.login()
            assertEquals(1, starts.size)
            finishCleanup.complete(Unit)
            runCurrent()
            assertFalse(controller.state.value.running)
            val outcome = if (invalidate != null) LoginTaskOutcome.CANCELLED
                else if (confirmed) LoginTaskOutcome.SUCCESS else LoginTaskOutcome.TIMED_OUT
            assertEquals(confirmed && invalidate == null, controller.state.value.completed)
            assertEquals(outcome, controller.state.value.outcome)
            if (background) {
                notice.suspendObservation()
                controller.awaitWifiSnapshot()
                controller.enterForeground()
                controller.wifiChanged(wifi)
                notice.resumeObservation(controller.state.value)
                notice.setVisible(true)
                runCurrent()
                assertEquals(outcome, controller.state.value.outcome)
                assertEquals(1, starts.size)
                assertEquals(if (confirmed) CampusTitlePhase.CONNECTED else CampusTitlePhase.TIMED_OUT, notice.state.value?.phase)
            }
        } finally {
            finishCleanup.complete(Unit)
            controller.cancel()
            service.onDestroy()
            runCurrent()
        }
    }
}
