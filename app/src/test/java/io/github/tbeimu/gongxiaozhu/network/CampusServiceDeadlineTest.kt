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

    private fun checkDeadline(confirmed: Boolean) = runTest {
        val finishCleanup = CompletableDeferred<Unit>()
        val starts = mutableListOf<String>()
        lateinit var callback: LoginProgress
        val controller = CampusLoginController(backgroundScope, CampusAuthenticator { _, _, _, progress ->
            callback = progress
            if (confirmed) progress.confirmed(LoginResult("虚构已确认连接", NetworkMode.DORM_WIFI, completed = true))
            try { awaitCancellation() } finally { withContext(NonCancellable) { finishCleanup.await() } }
        }, { error("No credential request expected") }, starts::add, {})
        val notice = CampusConnectionNotice(backgroundScope).apply { setVisible(true) }
        backgroundScope.launch { controller.state.collect(notice::update) }
        controller.configure(true, true, NetworkMode.AUTO, "fictional-account")
        controller.wifiChanged(WifiConnection("fictional-wifi", PortalTransport { error("No request expected") }))
        controller.enterForeground()
        check(controller.serviceStarted(starts.single()))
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
            controller.login()
            assertEquals(1, starts.size)
            finishCleanup.complete(Unit)
            runCurrent()
            assertFalse(controller.state.value.running)
            assertEquals(confirmed, controller.state.value.completed)
            assertEquals(if (confirmed) LoginTaskOutcome.SUCCESS else LoginTaskOutcome.TIMED_OUT, controller.state.value.outcome)
        } finally {
            finishCleanup.complete(Unit)
            controller.cancel()
            service.onDestroy()
            runCurrent()
        }
    }
}
