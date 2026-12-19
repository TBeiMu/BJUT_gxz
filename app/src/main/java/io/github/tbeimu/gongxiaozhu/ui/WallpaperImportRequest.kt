package io.github.tbeimu.gongxiaozhu.ui

import kotlinx.coroutines.CancellationException

/** Cancellation and the preferences pointer commit share one short critical section. */
internal class WallpaperImportRequest {
    private val lock = Any()
    private var cancelled = false
    private var committed: WallpaperPreferences? = null

    val committedPreferences: WallpaperPreferences? get() = synchronized(lock) { committed }

    fun cancel() = synchronized(lock) { cancelled = true }

    fun ensureActive() = synchronized(lock) {
        if (cancelled) throw CancellationException("图片导入已取消")
    }

    fun <T> commitIfActive(action: () -> T): T = synchronized(lock) {
        ensureActive()
        action()
    }

    fun commitPreferences(preferences: WallpaperPreferences, action: () -> Unit) = synchronized(lock) {
        ensureActive()
        action()
        committed = preferences
    }
}
