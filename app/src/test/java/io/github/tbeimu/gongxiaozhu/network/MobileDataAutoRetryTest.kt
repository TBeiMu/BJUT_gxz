package io.github.tbeimu.gongxiaozhu.network

import io.github.tbeimu.gongxiaozhu.data.AccountDraft
import io.github.tbeimu.gongxiaozhu.data.NetworkMode
import io.github.tbeimu.gongxiaozhu.data.VaultUnavailableException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileDataAutoRetryTest {
    private val account = AccountDraft(label = "虚构账号", username = "fictional-user", password = "offline-fixture")

    private class Fixture(
        scope: CoroutineScope,
        clock: MonotonicClock,
        authenticator: CampusAuthenticator,
        credentials: suspend (String?) -> AccountDraft? = { AccountDraft(label = "虚构", username = "u", password = "p") },
    ) {
        val starts = mutableListOf<String>()
        val observations = mutableListOf<Boolean>()
        val controller = CampusLoginController(
            scope = scope,
            authenticator = authenticator,
            credentials = credentials,
            startService = { starts += it },
            storageFailure = {},
            monotonicClock = clock,
            onMobileDataObservationChanged = { observations += it },
        )
        fun startLast(): String = starts.last().also { assertTrue(controller.serviceStarted(it)) }
    }

    private fun wifi(key: String = "600:wifi", ipv4: String = "10.21.3.4", transport: PortalTransport = PortalTransport { "" }) =
        WifiConnection(key, transport, configKey = "cfg-$key", ipv4Ready = true, ipv4Identity = ipv4, defaultNetwork = DefaultNetworkType.CELLULAR)

    @Test fun retriesExactlyOnceAfterRetryableFailureAndTimeoutWhenMobileDataTurnsOff() = runTest {
        for (failure in listOf(
            LoginResult(PortalProblem.CONNECTION.hint, problem = PortalProblem.CONNECTION, failureReason = LoginFailureReason.CONNECTION),
            LoginResult(PortalProblem.TIMED_OUT.hint, problem = PortalProblem.TIMED_OUT, failureReason = LoginFailureReason.TIMED_OUT),
        )) {
            val clock = MonotonicClock { testScheduler.currentTime }
            var runs = 0
            val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, _, _ ->
                runs++
                if (runs == 1) failure else LoginResult("公共 WiFi 认证成功", NetworkMode.PUBLIC_WIFI, completed = true)
            })
            f.controller.mobileDataChanged(MobileDataState.Known(1, true))
            f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
            f.controller.wifiChanged(wifi())
            f.controller.enterForeground()
            runCurrent()
            val first = f.startLast(); runCurrent()
            f.controller.serviceStopped(first); runCurrent()
            assertFalse(f.controller.state.value.completed)
            assertTrue(f.observations.last())

            f.controller.mobileDataChanged(MobileDataState.Known(1, false)); runCurrent()
            assertEquals(2, f.starts.size)
            assertTrue(f.controller.state.value.message.contains("已关闭移动数据"))
            val second = f.startLast(); runCurrent()
            f.controller.serviceStopped(second); runCurrent()
            assertTrue(f.controller.state.value.completed)
            assertFalse(f.observations.last())

            // Subsequent toggles after success never trigger again (B06/B32).
            f.controller.mobileDataChanged(MobileDataState.Known(1, true))
            f.controller.mobileDataChanged(MobileDataState.Known(1, false))
            runCurrent()
            assertEquals(2, f.starts.size)
        }
    }

    @Test fun mobileDataOffDuringRunningAuthWaitsForResultAndServiceCleanupBeforeRetrying() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val firstResult = CompletableDeferred<LoginResult>()
        val cleanup = CompletableDeferred<Unit>()
        var runs = 0
        val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, _, _ ->
            runs++
            if (runs == 1) {
                val res = firstResult.await()
                withContext(NonCancellable) { cleanup.await() }
                res
            } else LoginResult("重试成功", NetworkMode.PUBLIC_WIFI, completed = true)
        })
        f.controller.mobileDataChanged(MobileDataState.Known(1, true))
        f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        f.controller.wifiChanged(wifi())
        f.controller.enterForeground(); runCurrent()
        val first = f.startLast(); runCurrent()

        // Turn off mobile data while original auth is still in progress (B04/B05).
        f.controller.mobileDataChanged(MobileDataState.Known(1, false)); runCurrent()
        assertEquals(1, f.starts.size)
        assertTrue(f.controller.state.value.running)

        firstResult.complete(LoginResult(PortalProblem.CONNECTION.hint, problem = PortalProblem.CONNECTION))
        runCurrent()
        // Still cleaning up coroutine -> must NOT start concurrent retry!
        assertEquals(1, f.starts.size)

        cleanup.complete(Unit); runCurrent()
        // Coroutine done, but Android Foreground Service hasn't called serviceStopped yet (B05)!
        assertEquals(1, f.starts.size)

        f.controller.serviceStopped(first); runCurrent()
        assertEquals(2, f.starts.size)
        val second = f.startLast(); runCurrent()
        assertTrue(f.controller.state.value.completed)
        assertEquals(2, runs)
    }

    @Test fun mobileDataOffDuringRunningAuthDoesNotRetryIfOriginalSucceeds() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val gate = CompletableDeferred<Unit>()
        val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, _, _ ->
            gate.await(); LoginResult("已成功", NetworkMode.PUBLIC_WIFI, completed = true)
        })
        f.controller.mobileDataChanged(MobileDataState.Known(1, true))
        f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        f.controller.wifiChanged(wifi())
        f.controller.enterForeground(); runCurrent()
        val first = f.startLast(); runCurrent()

        f.controller.mobileDataChanged(MobileDataState.Known(1, false)); runCurrent()
        gate.complete(Unit); runCurrent()
        f.controller.serviceStopped(first); runCurrent()
        assertEquals(1, f.starts.size)
        assertTrue(f.controller.state.value.completed)
        assertFalse(f.observations.last())
    }

    @Test fun lateBaselineUnknownInitialOffDualSimSwitchAndReEnableDoNotFalseTrigger() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, _, _ ->
            LoginResult(PortalProblem.CONNECTION.hint, problem = PortalProblem.CONNECTION)
        })
        // Start with Unknown mobile data state (B08/B09).
        f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        f.controller.wifiChanged(wifi())
        f.controller.enterForeground(); runCurrent()
        val first = f.startLast(); runCurrent()
        f.controller.serviceStopped(first); runCurrent()

        // Late initial baseline = OFF (B07) -> must NOT retry.
        f.controller.mobileDataChanged(MobileDataState.Known(1, false)); runCurrent()
        assertEquals(1, f.starts.size)

        // Turn ON, then Unknown -> must NOT retry (B09).
        f.controller.mobileDataChanged(MobileDataState.Known(1, true)); runCurrent()
        f.controller.mobileDataChanged(MobileDataState.Unknown); runCurrent()
        assertEquals(1, f.starts.size)

        // Dual-SIM switch from SIM 1 (ON) to SIM 2 (OFF) -> resets baseline, NO false retry (B23).
        f.controller.mobileDataChanged(MobileDataState.Known(2, false)); runCurrent()
        assertEquals(1, f.starts.size)

        // Now SIM 2 goes ON -> OFF -> triggers ONCE, and retry failure never triggers a 3rd time (B10/B24).
        f.controller.mobileDataChanged(MobileDataState.Known(2, true)); runCurrent()
        f.controller.mobileDataChanged(MobileDataState.Known(2, false)); runCurrent()
        assertEquals(2, f.starts.size)
        val second = f.startLast(); runCurrent()
        f.controller.serviceStopped(second); runCurrent()

        f.controller.mobileDataChanged(MobileDataState.Known(2, true))
        f.controller.mobileDataChanged(MobileDataState.Known(2, false))
        runCurrent()
        assertEquals(2, f.starts.size)
    }

    @Test fun reEnablingMobileDataBeforeRetryStartsCancelsPendingRetry() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val gate = CompletableDeferred<Unit>()
        val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, _, _ ->
            gate.await(); LoginResult(PortalProblem.CONNECTION.hint, problem = PortalProblem.CONNECTION)
        })
        f.controller.mobileDataChanged(MobileDataState.Known(1, true))
        f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        f.controller.wifiChanged(wifi())
        f.controller.enterForeground(); runCurrent()
        val first = f.startLast(); runCurrent()

        f.controller.mobileDataChanged(MobileDataState.Known(1, false)); runCurrent()
        f.controller.mobileDataChanged(MobileDataState.Known(1, true)); runCurrent()
        gate.complete(Unit); runCurrent()
        f.controller.serviceStopped(first); runCurrent()
        assertEquals(1, f.starts.size)
    }

    @Test fun nonRetryableFailuresNeverTriggerAutoRetry() = runTest {
        val nonRetryable = listOf(
            LoginResult(PortalProblem.REJECTED.hint, problem = PortalProblem.REJECTED, failureReason = LoginFailureReason.REJECTED),
            LoginResult("账号欠费", failureReason = LoginFailureReason.ACCOUNT_RESTRICTED),
            LoginResult("需人工选择", needsChoice = true, failureReason = LoginFailureReason.NEEDS_CHOICE),
            LoginResult(PortalProblem.REDIRECT.hint, problem = PortalProblem.REDIRECT, failureReason = LoginFailureReason.REDIRECT),
            LoginResult(PortalProblem.RESPONSE.hint, problem = PortalProblem.RESPONSE, failureReason = LoginFailureReason.RESPONSE),
            LoginResult("需要验证码", failureReason = LoginFailureReason.MANUAL_ACTION_REQUIRED),
        )
        for (failure in nonRetryable) {
            val clock = MonotonicClock { testScheduler.currentTime }
            val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, _, _ -> failure })
            f.controller.mobileDataChanged(MobileDataState.Known(1, true))
            f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
            f.controller.wifiChanged(wifi())
            f.controller.enterForeground(); runCurrent()
            val first = f.startLast(); runCurrent()
            f.controller.serviceStopped(first); runCurrent()

            f.controller.mobileDataChanged(MobileDataState.Known(1, false)); runCurrent()
            assertEquals("Must not retry for ${failure.failureReason}", 1, f.starts.size)
        }
    }

    @Test fun invalidationEventsClearRetryEligibility() = runTest {
        val invalidators: List<Pair<String, (Fixture) -> Unit>> = listOf(
            "wifi_disconnect" to { it.controller.wifiChanged(null) },
            "wifi_switch" to { it.controller.wifiChanged(wifi(key = "601:wifi")) },
            "device_offline" to { it.controller.deviceOfflineRequested() },
            "auto_off" to { it.controller.configure(true, false, NetworkMode.AUTO, "acc-1") },
            "default_changed" to { it.controller.configure(true, true, NetworkMode.AUTO, "acc-2") },
            "account_edited" to { it.controller.accountWillChange("acc-1") },
            "mode_changed" to { it.controller.configure(true, true, NetworkMode.DORM_WIFI, "acc-1") },
            "user_cancel" to { it.controller.cancel() },
        )
        for ((label, invalidate) in invalidators) {
            val clock = MonotonicClock { testScheduler.currentTime }
            val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, _, _ ->
                LoginResult(PortalProblem.CONNECTION.hint, problem = PortalProblem.CONNECTION)
            })
            f.controller.mobileDataChanged(MobileDataState.Known(1, true))
            f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
            f.controller.wifiChanged(wifi())
            f.controller.enterForeground(); runCurrent()
            val first = f.startLast(); runCurrent()
            f.controller.serviceStopped(first); runCurrent()

            invalidate(f); runCurrent()
            f.controller.mobileDataChanged(MobileDataState.Known(1, false)); runCurrent()
            assertEquals("Expected no retry after $label", 1, f.starts.size)
        }
    }

    @Test fun quickSettingsFocusResumeAndSystemSettingsReturnDeduplicateToOneAuth() = runTest {
        // B25 + B27: Background mobile-data-off does NOT start in background; returning starts ONCE.
        val clock = MonotonicClock { testScheduler.currentTime }
        var runs = 0
        val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, _, _ ->
            runs++
            if (runs == 1) LoginResult(PortalProblem.CONNECTION.hint, problem = PortalProblem.CONNECTION)
            else LoginResult("补试成功", NetworkMode.PUBLIC_WIFI, completed = true)
        })
        f.controller.mobileDataChanged(MobileDataState.Known(1, true))
        f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        f.controller.wifiChanged(wifi())
        f.controller.enterForeground(); runCurrent()
        val first = f.startLast(); runCurrent()
        f.controller.serviceStopped(first); runCurrent()

        // Go to System Settings (background), turn OFF mobile data, return to foreground (B26/B27).
        f.controller.leaveForeground(); runCurrent()
        f.controller.mobileDataChanged(MobileDataState.Known(1, false)); runCurrent()
        assertEquals(1, f.starts.size) // Must NOT start while in background!

        f.controller.enterForeground(); runCurrent()
        assertEquals(2, f.starts.size) // Deduplicated: only ONE auth, not foreground auto + retry!
        val second = f.startLast(); runCurrent()
        f.controller.serviceStopped(second); runCurrent()
        assertTrue(f.controller.state.value.completed)
        assertEquals(2, f.starts.size)
    }

    @Test fun retryPreflightSkipsCredentialsWhenWifiIsAlreadyOnline() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var phase = 0
        var credentialReads = 0
        val transport = PortalTransport { request ->
            when (request.endpoint) {
                PortalEndpoint.PUBLIC_STATUS -> if (phase == 0) throw PortalException(PortalProblem.CONNECTION) else "{\"result\":1}"
                PortalEndpoint.DORM_STATUS -> throw PortalException(PortalProblem.CONNECTION)
                else -> error("Must not submit credentials when already online")
            }
        }
        val f = Fixture(backgroundScope, clock, CampusLogin(clock), credentials = { credentialReads++; account })
        f.controller.mobileDataChanged(MobileDataState.Known(1, true))
        f.controller.configure(true, true, NetworkMode.PUBLIC_WIFI, "acc-1")
        f.controller.wifiChanged(wifi(transport = transport))
        f.controller.enterForeground(); runCurrent()
        val first = f.startLast(); runCurrent()
        f.controller.serviceStopped(first); runCurrent()

        phase = 1
        f.controller.mobileDataChanged(MobileDataState.Known(1, false)); runCurrent()
        val second = f.startLast(); runCurrent()
        f.controller.serviceStopped(second); runCurrent()
        assertTrue(f.controller.state.value.completed)
        assertEquals(0, credentialReads)
        assertEquals(2, f.starts.size)
    }

    @Test fun staleTaskCancelAndRepeatedConfigureDoNotCorruptRetryState() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var runs = 0
        val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, _, _ ->
            runs++
            if (runs == 1) LoginResult(PortalProblem.CONNECTION.hint, problem = PortalProblem.CONNECTION)
            else LoginResult("补试成功", NetworkMode.PUBLIC_WIFI, completed = true)
        })
        f.controller.mobileDataChanged(MobileDataState.Known(1, true))
        f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        f.controller.wifiChanged(wifi())
        f.controller.enterForeground(); runCurrent()
        val first = f.startLast(); runCurrent()
        f.controller.serviceStopped(first); runCurrent()

        // Stale task id and unchanged recomposition configure calls (B28/B29).
        f.controller.cancel("stale-task-id")
        f.controller.serviceStopped("stale-task-id")
        repeat(5) { f.controller.configure(true, true, NetworkMode.AUTO, "acc-1") }
        runCurrent()

        f.controller.mobileDataChanged(MobileDataState.Known(1, false))
        f.controller.foregroundFocusResumed()
        runCurrent()
        assertEquals(2, f.starts.size)
        f.startLast(); runCurrent()
        assertTrue(f.controller.state.value.completed)
    }

    @Test fun manualLoginAndMobileDataOffRaceStartsOnlyOneTask() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var runs = 0
        val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, _, _ ->
            runs++
            if (runs == 1) LoginResult(PortalProblem.UNCONFIRMED.hint, problem = PortalProblem.UNCONFIRMED)
            else LoginResult("成功", NetworkMode.PUBLIC_WIFI, completed = true)
        })
        f.controller.mobileDataChanged(MobileDataState.Known(1, true))
        f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        f.controller.wifiChanged(wifi())
        f.controller.enterForeground(); runCurrent()
        val first = f.startLast(); runCurrent()
        f.controller.serviceStopped(first); runCurrent()

        f.controller.login()
        f.controller.mobileDataChanged(MobileDataState.Known(1, false))
        runCurrent()
        assertEquals(2, f.starts.size)
        f.startLast(); runCurrent()
        assertTrue(f.controller.state.value.completed)
    }

    @Test fun storageFailureDuringAuthDoesNotTriggerMobileDataRetry() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val f = Fixture(backgroundScope, clock, CampusAuthenticator { _, _, credentials, _ ->
            credentials(); error("unreachable")
        }, credentials = { throw VaultUnavailableException() })
        f.controller.mobileDataChanged(MobileDataState.Known(1, true))
        f.controller.configure(true, true, NetworkMode.AUTO, "acc-1")
        f.controller.wifiChanged(wifi())
        f.controller.enterForeground(); runCurrent()
        val first = f.startLast(); runCurrent()
        f.controller.serviceStopped(first); runCurrent()

        f.controller.mobileDataChanged(MobileDataState.Known(1, false)); runCurrent()
        assertEquals(1, f.starts.size)
        assertEquals(LoginFailureReason.STORAGE_UNAVAILABLE, f.controller.state.value.failureReason)
    }
}
