package io.github.tbeimu.gongxiaozhu.ui

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class WallpaperImportRequestTest {
    @Test fun successfulPreferencesCommitRemainsReadableAfterCancellation() {
        val request = WallpaperImportRequest()
        val next = WallpaperPreferences(preset = WallpaperPreset.MINT)
        var saved = false

        request.commitPreferences(next) { saved = true }
        request.cancel()

        assertTrue(saved)
        assertEquals(next, request.committedPreferences)
        assertThrows(CancellationException::class.java) { request.ensureActive() }
        assertNull(WallpaperImportRequest().committedPreferences)
    }

    @Test fun failedPreferencesCommitDoesNotPublishACommittedSnapshot() {
        val request = WallpaperImportRequest()
        val next = WallpaperPreferences(preset = WallpaperPreset.MINT)

        assertThrows(IOException::class.java) {
            request.commitPreferences(next) { throw IOException("Failed write") }
        }

        assertNull(request.committedPreferences)
        request.cancel()
        assertNull(request.committedPreferences)
        assertThrows(CancellationException::class.java) {
            request.commitPreferences(next) { error("Cancelled write") }
        }
        val other = WallpaperImportRequest()
        other.commitPreferences(next) {}
        assertEquals(next, other.committedPreferences)
        assertNull(request.committedPreferences)
    }

    @Test fun cancellationPreventsTheCommitAndDoesNotAffectANewRequest() {
        val request = WallpaperImportRequest()
        var saved = false
        request.cancel()

        assertThrows(CancellationException::class.java) { request.ensureActive() }
        assertThrows(CancellationException::class.java) { request.commitIfActive { saved = true } }
        assertFalse(saved)
        assertEquals("saved", WallpaperImportRequest().commitIfActive { "saved" })
    }

    @Test fun cancelWaitsForAnAlreadyStartedCommitToFinish() {
        val request = WallpaperImportRequest()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelling = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val saved = AtomicBoolean(false)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val commit = executor.submit {
                request.commitIfActive {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    saved.set(true)
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val cancel = executor.submit {
                cancelling.countDown()
                request.cancel()
                cancelled.countDown()
            }
            assertTrue(cancelling.await(5, TimeUnit.SECONDS))
            assertFalse(cancelled.await(100, TimeUnit.MILLISECONDS))
            assertFalse(saved.get())
            release.countDown()
            commit.get(5, TimeUnit.SECONDS)
            cancel.get(5, TimeUnit.SECONDS)
            assertTrue(saved.get())
            assertThrows(CancellationException::class.java) { request.commitIfActive { error("Late commit") } }
        } finally {
            release.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
