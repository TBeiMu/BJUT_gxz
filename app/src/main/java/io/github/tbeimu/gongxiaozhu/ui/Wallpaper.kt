package io.github.tbeimu.gongxiaozhu.ui

import android.app.WallpaperManager
import android.app.WallpaperColors
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withStateAtLeast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal class WallpaperState {
    var preferences by mutableStateOf(WallpaperPreferences())
    var image by mutableStateOf<ImageBitmap?>(null)
    var systemColors by mutableStateOf<List<Color>?>(null)
    var systemColorsUnavailable by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    var choose: () -> Unit = {}
    var cancelPhotoImport: () -> Unit = {}
    var clear: () -> Unit = {}
    var selectMode: (WallpaperMode) -> Unit = {}
    var selectPreset: (WallpaperPreset) -> Unit = {}
    var selectThemeMode: (AppThemeMode) -> Unit = {}
    var selectAccentPreset: (AccentPreset) -> Unit = {}
    var selectLiquidGlass: (Boolean) -> Unit = {}
    var previewBlur: (Float) -> Unit = {}
    var saveBlur: () -> Unit = {}
    var previewCardOpacity: (Float) -> Unit = {}
    var saveCardOpacity: () -> Unit = {}
    var applyAppearance: (AppThemeMode, AccentPreset, Int) -> Unit = { _, _, _ -> }

    fun acceptSystemColors(colors: List<Color>?) {
        if (!colors.isNullOrEmpty()) { systemColors = colors.take(3); systemColorsUnavailable = false }
        else systemColorsUnavailable = true
    }
}

private data class PendingWallpaperPhoto(val uri: Uri, val request: WallpaperImportRequest)

@Composable
internal fun rememberWallpaper(): WallpaperState {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val store = remember(context) { WallpaperStore(context) }
    val state = remember { WallpaperState().apply { busy = true } }
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf(WallpaperPreferences()) }
    var operation by remember { mutableStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    var pendingPhoto by remember { mutableStateOf<PendingWallpaperPhoto?>(null) }
    var pickerWaiting by remember { mutableStateOf(false) }
    var photoResultAllowed by remember { mutableStateOf(true) }

    fun cancelPhotoImport() {
        photoResultAllowed = false
        val pending = pendingPhoto
        pending?.request?.cancel()
        val committed = pending?.request?.committedPreferences
        if (pending != null || pickerWaiting) {
            if (loaded) operation++
            pendingPhoto = null
            pickerWaiting = false
            state.busy = !loaded
            if (committed != null) {
                // A completed atomic commit wins a concurrent page exit. Keep its pointer even
                // when the cancelled IO continuation never delivers the image to the UI.
                saved = committed
                state.preferences = committed
                state.busy = true
                val token = operation
                scope.launch {
                    var restored: Bitmap? = null
                    try {
                        owner.lifecycle.withStateAtLeast(Lifecycle.State.STARTED) {}
                        withContext(Dispatchers.IO) { store.loadImage(committed).also { restored = it } }
                        if (token == operation) {
                            state.image = restored?.asImageBitmap()
                            restored = null
                        }
                    } catch (error: CancellationException) { throw error }
                    catch (_: Exception) { if (token == operation) state.image = null }
                    finally { restored?.recycle(); if (token == operation) state.busy = false }
                }
            }
        }
    }

    fun commit(next: WallpaperPreferences) {
        if (state.busy) return
        state.busy = true
        val token = ++operation
        scope.launch {
            try {
                withContext(Dispatchers.IO) { store.save(next) }
                if (token == operation) { saved = next; state.preferences = next; state.message = null }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { if (token == operation) { state.preferences = saved; state.message = "个性化设置保存失败，已保留原设置" } }
            finally { if (token == operation) state.busy = false }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (photoResultAllowed) {
            pendingPhoto?.request?.cancel()
            if (loaded) operation++
            pickerWaiting = false
            pendingPhoto = uri?.let { PendingWallpaperPhoto(it, WallpaperImportRequest()) }
            state.busy = !loaded || pendingPhoto != null
        }
    }
    // Restored picker results may arrive before the first read after Activity recreation.
    // Finish that read first, then import using its snapshot; initialization never supersedes it.
    LaunchedEffect(pendingPhoto, loaded) {
        val pending = pendingPhoto
        if (!loaded || pending == null) return@LaunchedEffect
        val token = ++operation
        state.busy = true
        var importedBitmap: Bitmap? = null
        try {
            owner.lifecycle.withStateAtLeast(Lifecycle.State.STARTED) {}
            pending.request.ensureActive()
            val (preferences, bitmap) = withContext(Dispatchers.IO) {
                store.importPhoto(pending.uri, saved, pending.request).also { importedBitmap = it.second }
            }
            if (token == operation && pendingPhoto == pending) {
                saved = preferences; state.preferences = preferences
                state.image = bitmap.asImageBitmap(); state.message = null
                importedBitmap = null
            }
        } catch (error: CancellationException) { pending.request.cancel(); throw error }
        catch (_: Exception) { if (token == operation) state.message = "图片无法读取或保存，已保留原背景" }
        finally {
            importedBitmap?.recycle()
            if (token == operation) { pendingPhoto = null; state.busy = false }
        }
    }
    state.choose = {
        if (!state.busy) {
            photoResultAllowed = true
            pickerWaiting = true
            state.busy = true
            state.message = null
            try { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            catch (_: Exception) {
                photoResultAllowed = false; pickerWaiting = false
                state.busy = false; state.message = "暂时无法打开照片选择器"
            }
        }
    }
    state.cancelPhotoImport = ::cancelPhotoImport
    state.clear = { commit(saved.restoredDefault()) }
    state.selectMode = { mode ->
        if (mode == WallpaperMode.PHOTO && state.image == null) state.choose()
        else commit(saved.copy(mode = mode))
    }
    state.selectPreset = { commit(saved.copy(mode = WallpaperMode.PRESET, preset = it)) }
    state.selectThemeMode = { commit(saved.copy(themeMode = it)) }
    state.selectAccentPreset = { commit(saved.copy(accentPreset = it)) }
    state.selectLiquidGlass = { commit(saved.copy(liquidGlassEnabled = it)) }
    state.previewBlur = { if (!state.busy) state.preferences = state.preferences.copy(photoBlurDp = it.roundToInt().coerceIn(0, 24)) }
    state.saveBlur = { commit(state.preferences) }
    state.previewCardOpacity = { if (!state.busy) state.preferences = state.preferences.withOpacity(it.roundToInt()) }
    state.saveCardOpacity = { commit(state.preferences) }
    state.applyAppearance = { mode, accent, opacity -> commit(saved.copy(themeMode = mode, accentPreset = accent).withOpacity(opacity)) }

    LaunchedEffect(store) {
        val token = ++operation
        try {
            val preferences = withContext(Dispatchers.IO) { store.loadPreferences() }
            val image = try { withContext(Dispatchers.IO) { store.loadImage(preferences)?.asImageBitmap() } }
                catch (error: CancellationException) { throw error }
                catch (_: Exception) { if (token == operation) state.message = "原壁纸无法读取，暂时显示默认背景"; null }
            if (token == operation) { saved = preferences; state.preferences = preferences; state.image = image }
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { if (token == operation) state.message = "背景设置无法读取，暂时显示默认背景；可重新选择" }
        finally { if (token == operation) { loaded = true; state.busy = pendingPhoto != null } }
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            // Opening the system picker also stops the Activity; only cancel an actual import.
            if (event == Lifecycle.Event.ON_STOP && pendingPhoto != null) cancelPhotoImport()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            cancelPhotoImport()
        }
    }
    ObserveWallpaperColors(state)
    return state
}

@Composable
private fun ObserveWallpaperColors(state: WallpaperState) {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    DisposableEffect(owner, context, state.preferences.mode) {
        val manager = WallpaperManager.getInstance(context)
        var active = false
        var generation = 0
        var read: Job? = null
        var registered = false
        val listener = WallpaperManager.OnColorsChangedListener { colors, which ->
            if (active && which and WallpaperManager.FLAG_SYSTEM != 0) {
                generation++
                read?.cancel()
                state.acceptSystemColors(colors.toPalette())
            }
        }
        fun stop() {
            active = false; generation++; read?.cancel()
            if (registered) {
                runCatching { manager.removeOnColorsChangedListener(listener) }
                registered = false
            }
        }
        fun start() {
            if (active || state.preferences.mode != WallpaperMode.SYSTEM_COLORS) return
            active = true
            val token = ++generation
            registered = runCatching { manager.addOnColorsChangedListener(listener, Handler(Looper.getMainLooper())) }.isSuccess
            read = scope.launch {
                val colors = withContext(Dispatchers.IO) {
                    runCatching { manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM) }.getOrNull()
                }
                if (active && token == generation) state.acceptSystemColors(colors.toPalette())
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) { Lifecycle.Event.ON_START -> start(); Lifecycle.Event.ON_STOP -> stop(); else -> Unit }
        }
        owner.lifecycle.addObserver(observer)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) start()
        onDispose { stop(); owner.lifecycle.removeObserver(observer) }
    }
}

private fun WallpaperColors?.toPalette(): List<Color>? = this?.let {
    listOfNotNull(primaryColor, secondaryColor, tertiaryColor).map { color -> Color(color.toArgb()) }
}

/**
 * The page behind everything. Paper, not a poster: each preset is only a tint of near-white, so
 * the white cards on it stay crisp and nothing looks hazy. Dark presets are near-neutral charcoal.
 */
internal fun wallpaperPresetColors(preset: WallpaperPreset, dark: Boolean): List<Color> {
    val light = when (preset) {
        WallpaperPreset.BLUE_CYAN -> listOf(0xFFF1F4F7, 0xFFF8F8F7, 0xFFFBFAF8)
        WallpaperPreset.MINT -> listOf(0xFFE8F2EE, 0xFFF0F5F2, 0xFFF4F6F4)
        WallpaperPreset.LAVENDER -> listOf(0xFFEEEBF6, 0xFFF3F2F8, 0xFFF5F4F8)
        WallpaperPreset.PINK -> listOf(0xFFF6EBEF, 0xFFF8F2F3, 0xFFF7F4F4)
        WallpaperPreset.APRICOT -> listOf(0xFFF6EEE4, 0xFFF8F4EE, 0xFFF7F5F1)
        WallpaperPreset.GRAY -> listOf(0xFFEDEEEF, 0xFFF3F3F3, 0xFFF5F5F4)
    }.map { Color(it) }
    if (!dark) return light
    return wallpaperPresetSwatch(preset).map { lerp(it, Color(0xFF0F1115), .9f) }
}

/** The preset's own colour, as shown on its swatch in 个性化: the hue the paper is tinted with. */
internal fun wallpaperPresetSwatch(preset: WallpaperPreset): List<Color> = when (preset) {
    WallpaperPreset.BLUE_CYAN -> listOf(0xFFA9CDF4, 0xFFD0EAF0, 0xFFE5E8FA)
    WallpaperPreset.MINT -> listOf(0xFFA8DCCB, 0xFFD3EDE2, 0xFFE6F0ED)
    WallpaperPreset.LAVENDER -> listOf(0xFFC8B7E7, 0xFFE4DAF2, 0xFFE8E7F5)
    WallpaperPreset.PINK -> listOf(0xFFE8B9CF, 0xFFF4DFE7, 0xFFF0E8F1)
    WallpaperPreset.APRICOT -> listOf(0xFFE8C29E, 0xFFF3E2CD, 0xFFF5EBDF)
    WallpaperPreset.GRAY -> listOf(0xFFC5CFD8, 0xFFE2E7EB, 0xFFF0F2F5)
}.map { Color(it) }

@Composable
internal fun WallpaperBackground(wallpaper: WallpaperState, modifier: Modifier = Modifier) {
    val dark = gxz.dark
    val preferences = wallpaper.preferences
    val targetColors = if (preferences.mode == WallpaperMode.SYSTEM_COLORS && !wallpaper.systemColors.isNullOrEmpty()) {
        val source = wallpaper.systemColors!!
        // Wallpaper colours tint the paper the same way the presets do: a breath, not a wash.
        List(3) { index -> lerp(source.getOrElse(index) { source.last() },
            if (dark) Color(0xFF0F1115) else Color(0xFFF5F5F5), if (dark) .88f else .86f + index * .03f) }
    } else wallpaperPresetColors(if (preferences.mode == WallpaperMode.PRESET) preferences.preset else WallpaperPreset.BLUE_CYAN, dark)
    val radius = with(LocalDensity.current) { preferences.photoBlurDp.dp.toPx() }
    // A new background washes over the old one instead of switching: the whole app changes light together.
    val wash = tween<Color>(900, easing = Motion.Emphasized)
    val colors = if (LocalReducedMotion.current) targetColors else targetColors.mapIndexed { index, color ->
        animateColorAsState(color, wash, label = "背景色$index").value
    }
    val liquid = gxz.liquidGlassEnabled
    val preset = if (preferences.mode == WallpaperMode.PRESET) preferences.preset else WallpaperPreset.BLUE_CYAN
    val hues = if (preferences.mode == WallpaperMode.SYSTEM_COLORS) wallpaper.systemColors else null
    val photo = wallpaper.image.takeIf { preferences.mode == WallpaperMode.PHOTO }
    val strength = if (liquid) 1f else 0f
    val mix = if (LocalReducedMotion.current || photo != null) strength else
        animateFloatAsState(strength, tween(320, easing = Motion.Emphasized), label = "玻璃光晕").value
    val lights = if (mix > 0f && photo == null) key(dark) {
        liquidLights(preset, hues, dark).map { color ->
            if (LocalReducedMotion.current) color else animateColorAsState(color, wash, label = "玻璃光色").value
        }
    } else emptyList()
    Box(modifier.background(Brush.verticalGradient(colors))) {
        if (photo != null) {
            Image(photo, contentDescription = null,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    renderEffect = if (radius > 0f) BlurEffect(radius, radius, TileMode.Clamp) else null
                }, contentScale = ContentScale.Crop)
            // A photo needs a firmer veil than a gradient to keep ink legible.
            Box(Modifier.fillMaxSize().background(if (liquid) glassPhotoVeil(dark) else wallpaperPhotoVeil(preferences.activeOpacity, dark)))
        } else {
            if (mix < 1f) Canvas(Modifier.fillMaxSize()) {
                drawRect(Brush.radialGradient(listOf(colors[0].copy(alpha = if (dark) .5f else .9f), colors[0].copy(alpha = 0f)),
                    Offset(size.width * .2f, 0f), maxOf(size.width, size.height * .5f)), alpha = 1f - mix)
            }
            if (mix > 0f) Canvas(Modifier.fillMaxSize().graphicsLayer { alpha = mix }) {
                if (preferences.mode == WallpaperMode.PRESET) drawGlassPreset(preset, lights)
                else drawLiquidLights(lights, dark)
            }
        }
    }
}

/** A warm or cool counter-light for each preset; only painted, never stored. */
internal fun wallpaperPresetBloom(preset: WallpaperPreset): Color = Color(when (preset) {
    WallpaperPreset.BLUE_CYAN -> 0xFFFFD9C4
    WallpaperPreset.MINT -> 0xFFFFF0B8
    WallpaperPreset.LAVENDER -> 0xFFFFCFE0
    WallpaperPreset.PINK -> 0xFFFFDDB5
    WallpaperPreset.APRICOT -> 0xFFFFC7CF
    WallpaperPreset.GRAY -> 0xFFCFE0F5
})

@Composable
internal fun AppBackdrop(wallpaper: WallpaperState, content: @Composable () -> Unit) {
    val backdrop = rememberScheduleBackdrop()
    Box(Modifier.fillMaxSize()) {
        val frost = if (gxz.liquidGlassEnabled && wallpaper.preferences.mode == WallpaperMode.PHOTO &&
            wallpaper.image != null && wallpaper.preferences.photoBlurDp < 12) rememberScheduleBackdrop() else null
        WallpaperBackground(wallpaper, Modifier.fillMaxSize().recordFrost(frost, backdrop, wallpaper.preferences.photoBlurDp)
            .recordScheduleBackdrop(backdrop))
        CompositionLocalProvider(LocalWallpaperBackdrop provides backdrop, LocalGlassBackdrop provides (frost ?: backdrop)) {
            content()
        }
    }
}
