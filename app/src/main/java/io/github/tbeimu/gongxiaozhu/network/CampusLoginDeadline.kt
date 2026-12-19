package io.github.tbeimu.gongxiaozhu.network

/** Monotonic time used to give auth and its final reconciliation one shared budget. */
fun interface MonotonicClock {
    fun nowMillis(): Long
}

internal object SystemMonotonicClock : MonotonicClock {
    override fun nowMillis(): Long = System.nanoTime() / 1_000_000L
}

internal const val PORTAL_CALL_TIMEOUT_MS = 8_000L
internal const val LOGIN_WORK_TIMEOUT_MS = 15_000L
internal const val LOGIN_CLEANUP_BUDGET_MS = PORTAL_CALL_TIMEOUT_MS
internal const val LOGIN_TASK_TIMEOUT_MS = LOGIN_WORK_TIMEOUT_MS + LOGIN_CLEANUP_BUDGET_MS
internal const val CAMPUS_AUTH_TIMEOUT_MS = LOGIN_WORK_TIMEOUT_MS
internal const val CAMPUS_RECONCILIATION_TIMEOUT_MS = 10_000L

/**
 * The foreground service task is bounded to 23 seconds. Reserve the portal call timeout
 * for cancellation cleanup, then let authentication and reconciliation share the first
 * 15 seconds. Reconciliation can use up to 10 seconds when authentication finishes early.
 */
class CampusLoginDeadline private constructor(
    private val clock: MonotonicClock,
    private val workDeadlineMillis: Long,
    private val taskDeadlineMillis: Long,
) {
    fun remainingWorkMillis(phaseLimitMillis: Long): Long =
        (workDeadlineMillis - clock.nowMillis()).coerceIn(0L, phaseLimitMillis)

    fun workExpired(): Boolean = remainingWorkMillis(1L) == 0L

    fun remainingTaskMillis(): Long = (taskDeadlineMillis - clock.nowMillis()).coerceAtLeast(0L)

    companion object {
        fun start(clock: MonotonicClock = SystemMonotonicClock): CampusLoginDeadline {
            require(LOGIN_CLEANUP_BUDGET_MS in 1 until LOGIN_TASK_TIMEOUT_MS)
            val now = clock.nowMillis()
            return CampusLoginDeadline(
                clock = clock,
                workDeadlineMillis = now + LOGIN_WORK_TIMEOUT_MS,
                taskDeadlineMillis = now + LOGIN_TASK_TIMEOUT_MS,
            )
        }
    }
}
