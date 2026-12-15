package io.github.tbeimu.gongxiaozhu

import android.app.WallpaperManager
import android.app.UiAutomation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import io.github.tbeimu.gongxiaozhu.ui.*
import io.github.tbeimu.gongxiaozhu.schedule.*
import java.io.File
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Rule
import org.junit.Test

class WallpaperTest {
    @get:Rule val compose = createAndroidComposeRule<WallpaperTestActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store get() = WallpaperStore(context)
    private lateinit var state: WallpaperState
    private var observedDark = false
    private var observedAccent = Color.Unspecified
    private var observedBrandAccent = Color.Unspecified
    private var observedPrimary = Color.Unspecified
    private var observedTertiary = Color.Unspecified
    private var observedGlassAlpha = 0f
    private val settings get() = File(context.noBackupFilesDir, "wallpaper.json")
    private val blockedWrite get() = File(context.noBackupFilesDir, "wallpaper.json.new")

    @Before fun clean() {
        check(context.packageName.endsWith(".debug"))
        unblock()
        store.save(WallpaperPreferences())
        context.noBackupFilesDir.listFiles()?.filter {
            it.name == "wallpaper.jpg" || Regex("wallpaper-[a-f0-9-]+\\.jpg").matches(it.name)
        }?.forEach { it.delete() }
    }

    @After fun finish() {
        compose.runOnUiThread { WallpaperTestActivity.scene = null }
        unblock()
        store.clear()
        File(context.cacheDir, "wallpaper-test.png").delete()
    }

    private fun unblock() {
        if (blockedWrite.isDirectory) { File(blockedWrite, "blocked").delete(); blockedWrite.delete() }
    }

    private fun image(color: Int = android.graphics.Color.BLUE): File {
        val file = File(context.cacheDir, "wallpaper-test.png")
        Bitmap.createBitmap(64, 96, Bitmap.Config.ARGB_8888).apply {
            eraseColor(color)
            file.outputStream().use { compress(Bitmap.CompressFormat.PNG, 100, it) }
            recycle()
        }
        return file
    }

    private fun show(fontScale: Float = 1f, reduceMotion: Boolean = false) {
        compose.runOnUiThread { WallpaperTestActivity.scene = {
            state = rememberWallpaper()
            GongXiaoZhuTheme(state.preferences) {
            val palette = gxz
            val primary = androidx.compose.material3.MaterialTheme.colorScheme.primary
            val tertiary = androidx.compose.material3.MaterialTheme.colorScheme.tertiary
            SideEffect {
                observedDark = palette.dark
                observedAccent = palette.accent
                observedBrandAccent = palette.brandAccent
                observedPrimary = primary
                observedTertiary = tertiary
                observedGlassAlpha = palette.glass.alpha
            }
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale),
                LocalReducedMotion provides (reduceMotion || LocalReducedMotion.current)) {
                AppBackdrop(state) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                        WallpaperSettingsPanel(state)
                    }
                }
            }
        } } }
        compose.waitUntil(5000) { ::state.isInitialized && !state.busy }
    }

    @Test fun legacyPhotoMigratesUnblurredAndModeChangesRetainItsBytes() {
        settings.delete()
        val legacy = File(context.noBackupFilesDir, "wallpaper.jpg")
        image().copyTo(legacy, overwrite = true)
        val bytes = legacy.readBytes()
        show()
        assertEquals(WallpaperMode.PHOTO, state.preferences.mode)
        assertEquals(0, state.preferences.photoBlurDp)
        compose.onNodeWithTag("wallpaper_mode_PRESET").performScrollTo().performClick()
        compose.waitUntil { !state.busy }
        compose.onNodeWithTag("wallpaper_preset_PINK").performScrollTo().performClick()
        compose.waitUntil { !state.busy }
        assertEquals(WallpaperPreset.PINK, store.loadPreferences().preset)
        compose.onNodeWithTag("wallpaper_mode_PHOTO").performScrollTo().performClick()
        compose.waitUntil { !state.busy }
        assertEquals(0, state.preferences.photoBlurDp)
        compose.onNodeWithTag("wallpaper_restore").performScrollTo().performClick()
        compose.waitUntil { !state.busy }
        assertEquals(WallpaperMode.PRESET, store.loadPreferences().mode)
        assertArrayEquals(bytes, legacy.readBytes())
        assertNotNull(store.loadImage(store.loadPreferences()))
    }

    @Test fun sixGlassPresetsHaveDedicatedNamesAndPersist() {
        store.save(WallpaperPreferences(liquidGlassEnabled = true))
        show(1.6f)
        val names = listOf("冰蓝留白", "薄荷微光", "白桃雾", "柔彩渐变", "深海蓝", "午夜靛蓝")
        for ((index, preset) in WallpaperPreset.entries.withIndex()) {
            val tag = "wallpaper_preset_${preset.name}"
            compose.onNodeWithTag(tag).performScrollTo()
            compose.onNodeWithText(names[index]).assertIsDisplayed()
            compose.onNodeWithTag(tag).performClick()
            compose.waitUntil(5000) { !state.busy && store.loadPreferences().preset == preset }
            compose.onNodeWithTag(tag).assertIsSelected()
        }
        preview("glass-six-presets")
    }

    @Test fun sixPresetsPersistAndRemainUsableWithLargeText() {
        show(1.6f)
        for (preset in WallpaperPreset.entries) {
            compose.onNodeWithTag("wallpaper_preset_${preset.name}").performScrollTo().performClick()
            compose.waitUntil { !state.busy }
            compose.onNodeWithTag("wallpaper_preset_${preset.name}").assertIsSelected()
            assertEquals(preset, WallpaperStore(context).loadPreferences().preset)
        }
        preview("wallpaper-presets-large")
        val palettes = WallpaperPreset.entries.map { wallpaperPresetColors(it, false) }
        assertEquals(6, palettes.toSet().size)
    }

    @Test fun appearanceControlsPersistAndRecommendedCombosPreserveWallpaper() {
        store.save(WallpaperPreferences(preset = WallpaperPreset.MINT))
        val photo = store.importPhoto(Uri.fromFile(image()), store.loadPreferences()).first
        show()
        compose.onNodeWithTag("theme_mode_DARK").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().themeMode == AppThemeMode.DARK }
        compose.runOnIdle {
            assertTrue(observedDark)
            assertEquals(Color(0xFFECEDEF), observedPrimary)
            assertEquals(Color(0xFFFF6E52), observedTertiary)
            val controller = WindowInsetsControllerCompat(compose.activity.window, compose.activity.window.decorView)
            assertFalse(controller.isAppearanceLightStatusBars)
            assertFalse(controller.isAppearanceLightNavigationBars)
        }

        compose.onNodeWithTag("accent_BLUE").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().accentPreset == AccentPreset.BLUE }
        compose.runOnIdle {
            assertEquals(Color(0xFF83B8FF), observedAccent)
            assertEquals(Color(0xFFFF6E52), observedBrandAccent)
            assertEquals(Color(0xFFFF6E52), observedTertiary)
        }

        compose.onNodeWithTag("card_transparency_20").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 80 }
        compose.runOnIdle { assertEquals(.8f, observedGlassAlpha, .002f) }

        compose.onNodeWithTag("appearance_combo_NIGHT").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().accentPreset == AccentPreset.GREEN }
        val result = store.loadPreferences()
        assertEquals(AppThemeMode.DARK, result.themeMode)
        assertEquals(92, result.cardOpacityPercent)
        assertEquals(WallpaperMode.PHOTO, result.mode)
        assertEquals(WallpaperPreset.MINT, result.preset)
        assertEquals(photo.photoName, result.photoName)
        assertEquals(photo.photoBlurDp, result.photoBlurDp)
        assertTrue(File(context.noBackupFilesDir, photo.photoName!!).exists())
        compose.runOnIdle { assertTrue(observedDark) }

        val previousState = state
        compose.activityRule.scenario.recreate()
        compose.waitUntil(5000) { state !== previousState && !state.busy }
        compose.runOnIdle {
            assertEquals(result, state.preferences)
            assertNotNull(state.image)
            assertTrue(observedDark)
            assertEquals(.92f, observedGlassAlpha, .002f)
        }

        compose.onNodeWithTag("appearance_combo_SKY").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().themeMode == AppThemeMode.LIGHT }
        compose.runOnIdle {
            assertFalse(observedDark)
            assertEquals(Color(0xFF276BC0), observedAccent)
            assertEquals(Color(0xFFE5482E), observedTertiary)
            val controller = WindowInsetsControllerCompat(compose.activity.window, compose.activity.window.decorView)
            assertTrue(controller.isAppearanceLightStatusBars)
            assertTrue(controller.isAppearanceLightNavigationBars)
        }
        assertEquals(WallpaperMode.PHOTO, store.loadPreferences().mode)
        assertEquals(photo.photoName, store.loadPreferences().photoName)

        compose.onNodeWithTag("wallpaper_restore").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().themeMode == AppThemeMode.SYSTEM }
        val reset = store.loadPreferences()
        assertEquals(AccentPreset.VERMILION, reset.accentPreset)
        assertEquals(96, reset.cardOpacityPercent)
        assertEquals(WallpaperPreset.BLUE_CYAN, reset.preset)
        assertEquals(photo.photoName, reset.photoName)
        assertEquals(photo.photoBlurDp, reset.photoBlurDp)
        assertTrue(File(context.noBackupFilesDir, photo.photoName!!).exists())
        compose.runOnIdle {
            val systemDark = compose.activity.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            assertEquals(systemDark, observedDark)
        }
    }

    @Test fun appearanceOptionsRemainReachableWithLargeText() {
        show(1.6f)
        compose.onNodeWithTag("theme_mode_DARK").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().themeMode == AppThemeMode.DARK }
        preview("appearance-large-text-dark-theme")
        compose.onNodeWithTag("accent_VIOLET").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().accentPreset == AccentPreset.VIOLET }
        compose.onNodeWithTag("accent_VIOLET").assertIsSelected()
        preview("appearance-large-text-dark-accent")
        compose.onNodeWithTag("card_transparency_20").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 80 }
        preview("appearance-large-text-transparency")
        compose.onNodeWithTag("appearance_combo_SKY").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().themeMode == AppThemeMode.LIGHT }
        compose.runOnIdle { assertFalse(observedDark) }
        preview("appearance-large-text")
    }

    @Test fun transparencySliderAcceptsTouchAtBothEndsAndPersistsItsPreview() {
        show()
        compose.onNodeWithText("一键应用，保留当前壁纸").assertDoesNotExist()
        compose.onNodeWithText("只改变强调标记，课程颜色保持原样。").assertDoesNotExist()
        compose.onNodeWithText("数值越大，卡片越透明；100% 时卡片底色完全透明。").assertDoesNotExist()
        val slider = compose.onNodeWithTag("card_transparency_slider").performScrollTo()
        slider.assertContentDescriptionEquals("卡片通透度")
        val track = compose.onNodeWithTag("card_transparency_slider_track", useUnmergedTree = true)
        val thumb = compose.onNodeWithTag("card_transparency_slider_thumb", useUnmergedTree = true)
        // Material adds an accessibility margin around the slider. Gesture coordinates
        // come from the painted track, rather than that expanded semantics rectangle.
        track.performTouchInput { click(centerRight) }
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 0 }
        compose.onNodeWithTag("card_transparency_value").assertTextEquals("100%")
        slider.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "100%"))
        compose.runOnIdle { assertEquals(0f, observedGlassAlpha, .002f) }
        assertEquals(track.fetchSemanticsNode().boundsInRoot.right,
            thumb.fetchSemanticsNode().boundsInRoot.center.x, 1.5f)
        preview("appearance-refined-touch-right")
        track.performTouchInput { click(centerLeft) }
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 100 }
        compose.onNodeWithTag("card_transparency_value").assertTextEquals("0%")
        slider.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "0%"))
        compose.runOnIdle { assertEquals(1f, observedGlassAlpha, .002f) }
        assertEquals(track.fetchSemanticsNode().boundsInRoot.left,
            thumb.fetchSemanticsNode().boundsInRoot.center.x, 1.5f)
        preview("appearance-refined-touch-left-0")
        val opaqueState = state
        compose.activityRule.scenario.recreate()
        compose.waitUntil(5000) { state !== opaqueState && !state.busy }
        compose.runOnIdle { assertEquals(100, state.preferences.cardOpacityPercent) }
        compose.runOnIdle { assertEquals(1f, observedGlassAlpha, .002f) }
        slider.performScrollTo()
        compose.onNodeWithTag("card_transparency_value").assertTextEquals("0%")
        val sliderBounds = slider.fetchSemanticsNode().boundsInRoot
        val thumbCenter = thumb.fetchSemanticsNode().boundsInRoot.center - sliderBounds.topLeft
        // A real drag may continue past the last painted tick; include its thumb radius.
        val dragEnd = androidx.compose.ui.geometry.Offset(
            track.fetchSemanticsNode().boundsInRoot.right - sliderBounds.left +
                thumb.fetchSemanticsNode().boundsInRoot.width / 2, thumbCenter.y)
        slider.performTouchInput { swipe(thumbCenter, dragEnd, durationMillis = 300) }
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 0 }
        val previousState = state
        compose.activityRule.scenario.recreate()
        compose.waitUntil(5000) { state !== previousState && !state.busy }
        compose.runOnIdle { assertEquals(0f, observedGlassAlpha, .002f) }
        compose.onNodeWithTag("card_transparency_100").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("card_transparency_slider").performScrollTo()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(20f) }
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 80 }
        compose.onNodeWithTag("card_transparency_20").assertIsSelected()
        compose.onNodeWithTag("card_transparency_100").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 0 }
        compose.onNodeWithTag("card_transparency_100").assertIsSelected()
        compose.onNodeWithTag("card_transparency_slider").performScrollTo()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(50f) }
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 50 }
        compose.onNodeWithTag("card_transparency_value").assertTextEquals("50%")
    }

    @Test fun refinedGroupsRemainOperableAtDoubleFontScale() {
        show(2f)
        compose.onNodeWithTag("wallpaper_preview").assertIsDisplayed()
        preview("appearance-refined-double-font-preview")
        listOf("PAPER", "SKY", "NIGHT").forEach { name ->
            compose.onNodeWithTag("appearance_combo_$name").performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntil(5000) { !state.busy }
            compose.onNodeWithTag("appearance_combo_$name").assertIsSelected()
        }
        preview("appearance-refined-double-font-combos")
        compose.onNodeWithTag("wallpaper_mode_PRESET").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("wallpaper_preset_APRICOT").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy }
        compose.onNodeWithTag("wallpaper_preset_APRICOT").assertIsSelected()
        preview("appearance-refined-double-font-background")
        compose.onNodeWithTag("theme_mode_LIGHT").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().themeMode == AppThemeMode.LIGHT }
        compose.onNodeWithTag("accent_BLUE").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().accentPreset == AccentPreset.BLUE }
        compose.onNodeWithTag("accent_BLUE").assertIsSelected()
        preview("appearance-refined-double-font-colors")
        compose.onNodeWithTag("card_transparency_4").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 96 }
        preview("appearance-refined-double-font-cards")
        compose.onNodeWithTag("card_transparency_100").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 0 }
        compose.onNodeWithTag("card_transparency_100").assertIsSelected()
        preview("appearance-refined-double-font-100")
        compose.onNodeWithTag("wallpaper_restore").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy }
        assertEquals(WallpaperPreferences(), store.loadPreferences())
        preview("appearance-refined-double-font-footer")
    }

    @Test fun liquidGlassSwitchPersistsAndRestoresAcrossActivityRecreation() {
        show()
        val toggle = compose.onNodeWithTag("liquid_glass_toggle")
        toggle.performScrollTo().assertIsDisplayed()
        toggle.assertIsOff()
        compose.onNodeWithTag("glass_preview_dock").assertDoesNotExist()
        toggle.performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().liquidGlassEnabled }
        toggle.assertIsOn()
        compose.onNodeWithTag("glass_preview_dock").assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithText("卡片通透度 58%", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(42, state.preferences.activeOpacity)
        preview("liquid-glass-enabled")
        compose.onNodeWithTag("card_transparency_20").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().activeOpacity == 80 }

        val previousState = state
        compose.activityRule.scenario.recreate()
        compose.waitUntil(5000) { state !== previousState && !state.busy }
        assertTrue(state.preferences.liquidGlassEnabled)
        assertEquals(80, state.preferences.activeOpacity)
        toggle.performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("卡片通透度 20%", useUnmergedTree = true).assertIsDisplayed()
        toggle.performClick()
        compose.waitUntil(5000) { !state.busy && !store.loadPreferences().liquidGlassEnabled }
        assertFalse(state.preferences.liquidGlassEnabled)
        compose.onNodeWithTag("glass_preview_dock").assertDoesNotExist()
        assertEquals(96, state.preferences.activeOpacity)
        toggle.performClick()
        compose.waitUntil(5000) { !state.busy && state.preferences.activeOpacity == 80 }
        compose.onNodeWithTag("wallpaper_restore").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences() == WallpaperPreferences() }
    }

    @Test fun glassPreviewTracksThemeAccentAndUnsavedTransparencyWithoutChangingItsLayout() {
        val saved = WallpaperPreferences(liquidGlassEnabled = true, preset = WallpaperPreset.LAVENDER,
            themeMode = AppThemeMode.DARK, accentPreset = AccentPreset.GREEN)
        store.save(saved)
        show()
        val sample = compose.onNodeWithTag("wallpaper_preview")
        val dock = compose.onNodeWithTag("glass_preview_dock")
        val bounds = dock.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("深色 · 松绿 · 白桃雾").assertIsDisplayed()
        preview("glass-settings-dark")
        val accent = accentColors(AccentPreset.GREEN, true).first
        val pixels = dock.captureToImage().toPixelMap()
        val dot = pixels[pixels.width / 6, (pixels.height * 47 / 58)]
        assertEquals(accent.green, dot.green, .055f)
        assertEquals(accent.red, dot.red, .055f)
        val original = sample.captureToImage().asAndroidBitmap()
        for (opacity in listOf(0, 100)) {
            compose.runOnIdle { state.previewCardOpacity(opacity.toFloat()) }
            compose.onNodeWithText("卡片通透度 ${100 - opacity}%", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(bounds, dock.fetchSemanticsNode().boundsInRoot)
            assertFalse(original.sameAs(sample.captureToImage().asAndroidBitmap()))
            assertEquals(saved, store.loadPreferences())
            preview("glass-settings-dark-${100 - opacity}")
        }
        compose.runOnIdle { state.previewCardOpacity(42f) }
        compose.onNodeWithTag("appearance_combo_SKY").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && state.preferences.themeMode == AppThemeMode.LIGHT }
        sample.performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("浅色 · 晴空蓝 · 白桃雾").assertExists()
        assertTrue(dock.captureToImage().toPixelMap()[pixels.width / 6, pixels.height * 47 / 58].blue > .65f)
    }

    @Test fun glassChoicesKeepSelectionWithReducedMotion() {
        store.save(WallpaperPreferences(liquidGlassEnabled = true, themeMode = AppThemeMode.DARK,
            accentPreset = AccentPreset.GREEN, preset = WallpaperPreset.LAVENDER))
        show(reduceMotion = true)
        compose.onNodeWithTag("theme_mode_DARK").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("card_transparency_58").performScrollTo().assertIsSelected()
        preview("glass-controls-dark")
        compose.onNodeWithTag("card_transparency_100").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().activeOpacity == 0 }
        compose.onNodeWithTag("card_transparency_100").assertIsSelected()
        compose.onNodeWithTag("theme_mode_LIGHT").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && store.loadPreferences().themeMode == AppThemeMode.LIGHT }
        compose.onNodeWithTag("theme_mode_LIGHT").assertIsSelected()
        compose.onNodeWithTag("theme_mode_DARK").assertIsNotSelected()
        compose.onNodeWithTag("card_transparency_100").performScrollTo().assertIsSelected()
        assertWholePercentage()
        preview("glass-controls-light")
    }

    private fun assertWholePercentage() {
        compose.onNode(hasText("100%") and hasAnyAncestor(hasTestTag("card_transparency_100")), useUnmergedTree = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { get ->
                val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                assertTrue(get(results))
                val layout = results.single()
                assertEquals(1, layout.lineCount)
                assertEquals(4, layout.getLineEnd(0, visibleEnd = true))
                assertFalse(layout.isLineEllipsized(0))
                // Semantics can report intrinsic paragraph overflow even when the entire
                // line fits. Check the rendered extents against the assigned width.
                val width = minOf(layout.size.width, layout.layoutInput.constraints.maxWidth)
                assertTrue(layout.getLineLeft(0) >= 0f && layout.getLineRight(0) <= width)
                repeat(4) { index ->
                    val bounds = layout.getBoundingBox(index)
                    assertTrue("$index $bounds in $width", bounds.width > 0f && bounds.left >= 0f && bounds.right <= width)
                }
            }
    }

    @Test fun glassPreviewSamplesItsOwnPhotoAndKeepsItAlignedWhenScrolled() {
        val photo = Bitmap.createBitmap(320, 176, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until width) for (y in 0 until height) setPixel(x, y,
                if (x % 8 < 4) android.graphics.Color.BLACK
                else if (y < 88) android.graphics.Color.RED else android.graphics.Color.BLUE)
        }
        val local = WallpaperState().apply {
            image = photo.asImageBitmap()
            preferences = WallpaperPreferences(mode = WallpaperMode.PHOTO, photoName = "wallpaper.jpg", photoBlurDp = 0,
                themeMode = AppThemeMode.LIGHT, liquidGlassEnabled = true)
        }
        lateinit var scroll: androidx.compose.foundation.ScrollState
        compose.runOnUiThread { WallpaperTestActivity.scene = {
            GongXiaoZhuTheme(local.preferences) {
                AppBackdrop(local) {
                    scroll = rememberScrollState()
                    Column(Modifier.fillMaxSize().verticalScroll(scroll), horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(Modifier.height(100.dp))
                        AppearancePreview(local, gxz, Modifier.size(280.dp, 154.dp).testTag("sample"))
                        Spacer(Modifier.height(1000.dp))
                    }
                }
            }
        } }
        val sample = compose.onNodeWithTag("sample")
        val before = sample.captureToImage().toPixelMap()
        compose.runOnIdle { scroll.dispatchRawDelta(before.height / 2f) }
        val after = sample.captureToImage().toPixelMap()
        // The uncovered space below the timetable should retain the original stripes.
        val gridY = (before.height * .65f).toInt()
        val gridBand = before.width / 8 until before.width * 45 / 100
        val blues = gridBand.map { x -> after[x, gridY].blue }
        assertTrue(blues.max() - blues.min() > .23f)
        // The grade tile still blurs the same photo as the preview scrolls.
        val y = (before.height * .635f).toInt()
        val band = before.width * 72 / 100 until before.width * 89 / 100
        for (x in band step 9) {
            assertTrue("Lower half of the preview should be blue", after[x, y].blue > after[x, y].red + .05f)
            assertEquals(before[x, y].blue, after[x, y].blue, .016f)
        }
        compose.runOnIdle { local.preferences = local.preferences.withOpacity(0) }
        val clear = sample.captureToImage().toPixelMap()
        fun variation(map: androidx.compose.ui.graphics.PixelMap) = band.sumOf { x ->
            abs(map[x, y].blue - map[x - 1, y].blue).toDouble()
        }
        assertTrue(variation(clear) > 1.0)
        assertTrue(variation(after) < variation(clear) * .15)
        compose.runOnIdle { local.preferences = local.preferences.withOpacity(100) }
        val opaque = sample.captureToImage().toPixelMap()
        assertTrue(band.all { opaque[it, y] == Color.White })
    }

    @Test fun glassControlsSurviveScrollingAtDoubleFontScaleAndFailedSave() {
        store.save(WallpaperPreferences(liquidGlassEnabled = true, cardOpacityPercent = 76))
        show(2f)
        val toggle = compose.onNodeWithTag("liquid_glass_toggle")
        toggle.performScrollTo().assertIsOn().performTouchInput { swipeUp() }
        compose.onNodeWithTag("appearance_combo_NIGHT").performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && state.preferences.themeMode == AppThemeMode.DARK }
        compose.onNodeWithTag("card_transparency_58").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5000) { !state.busy && state.preferences.activeOpacity == 42 }
        compose.onNodeWithTag("card_transparency_100").performScrollTo().assertIsDisplayed()
        assertWholePercentage()
        val saved = store.loadPreferences()
        assertTrue(saved.liquidGlassEnabled)
        assertEquals(76, saved.cardOpacityPercent)
        assertTrue(blockedWrite.mkdir()); File(blockedWrite, "blocked").writeText("fictional failure")
        toggle.performScrollTo().performClick()
        compose.waitUntil(5000) { !state.busy && state.message != null }
        toggle.assertIsOn()
        assertEquals(saved, store.loadPreferences())
        assertEquals(saved, state.preferences)
    }

    @Test fun openGridShowsThePhotoAndCoursesKeepTheirTintAtFullTransparency() {
        val day = java.time.LocalDate.of(2026, 12, 14)
        val dates = (0L..6L).map { day.plusDays(it).toString() }
        val identity = ScheduleIdentity("fictional-colour")
        val courses = (0..4).map { index ->
            ScheduleCourse("sample-$index", listOf("经济学", "工程设计", "数学", "法学", "基础英语")[index],
                dates[if (index == 1) 0 else index], if (index == 1) listOf(5, 6) else listOf(1, 2), "A10$index")
        }
        val schedule = ScheduleUiState(loading = false, data = ScheduleData(identity = identity,
            complete = SemesterSchedule(identity, ScheduleTerm("2026-2027", "1", 1, 1),
                listOf(ScheduleWeek(1, dates, courses)), 1)))
        val local = WallpaperState().apply {
            image = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply {
                for (x in 0 until width) for (y in 0 until height) setPixel(x, y,
                    if (x % 8 < 4) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            }.asImageBitmap()
            preferences = WallpaperPreferences(mode = WallpaperMode.PHOTO, photoName = "wallpaper.jpg", photoBlurDp = 0,
                themeMode = AppThemeMode.LIGHT, liquidGlassEnabled = true)
        }
        compose.runOnUiThread { WallpaperTestActivity.scene = {
            GongXiaoZhuTheme(local.preferences) {
                AppBackdrop(local) {
                    ScheduleHome(schedule, Modifier, {}, {}, {}, {}, todayProvider = { day },
                        nowProvider = { java.time.LocalTime.of(8, 30) })
                }
            }
        } }
        compose.onNodeWithText("● 正在上课").assertIsDisplayed()
        preview("course-photo-today")
        compose.onNodeWithTag("schedule_mode").performClick()
        val grid = compose.onNodeWithTag("schedule_pager")
        val block = compose.onNodeWithTag("course_1_0_5")
        val normal = block.captureToImage().asAndroidBitmap()
        preview("course-photo-week")
        // A blank strip above the weekday labels must show the unblurred photo in both modes.
        fun assertOpenGrid() {
            val map = grid.captureToImage().toPixelMap()
            val samples = (map.width / 5 until map.width * 4 / 5).map { map[it, 2].red }
            assertTrue("wallpaper range ${samples.max() - samples.min()}", samples.max() - samples.min() > .23f)
        }
        assertOpenGrid()
        compose.runOnIdle { local.preferences = local.preferences.withOpacity(0) }
        assertTrue(normal.sameAs(block.captureToImage().asAndroidBitmap()))
        block.performClick()
        compose.onNodeWithTag("course_details").assertIsDisplayed()
        compose.onNodeWithText("关闭").performClick()
        compose.runOnIdle { local.preferences = local.preferences.copy(liquidGlassEnabled = false, cardOpacityPercent = 100) }
        assertOpenGrid()
        assertFalse(normal.sameAs(block.captureToImage().asAndroidBitmap()))
    }

    @Test fun glassDockAndHomeKeepNavigationAcrossThemes() {
        val now = java.time.LocalDateTime.of(2026, 12, 14, 10, 0)
        val identity = ScheduleIdentity("fictional-glass")
        val dates = (0L..6L).map { now.toLocalDate().plusDays(it).toString() }
        val courses = listOf("工程数学", "交互设计", "数据结构", "流体力学", "大学英语", "工程制图").mapIndexed { i, name ->
            val first = i % 3 * 2 + 1
            ScheduleCourse("demo-$i", name, dates[i % 5], listOf(first, first + 1), "教学楼 ${201 + i}")
        }
        val schedule = ScheduleUiState(loading = false, data = ScheduleData(identity = identity,
            complete = SemesterSchedule(identity, ScheduleTerm("2026-2027", "1", 1, 1),
                listOf(ScheduleWeek(1, dates, courses)), 1)))
        val local = WallpaperState().apply { preferences = WallpaperPreferences(liquidGlassEnabled = true, themeMode = AppThemeMode.LIGHT) }
        val tab = mutableStateOf(Tab.MY)
        var destination: MyDestination? = null
        compose.runOnUiThread { WallpaperTestActivity.scene = {
            GongXiaoZhuTheme(local.preferences) {
                AppShell(tab.value, { tab.value = it }, local, remember { SnackbarHostState() }) { insets ->
                    when (tab.value) {
                        Tab.MY -> MyHomeScreen(AppUiState(loading = false), Modifier.padding(insets),
                            nowProvider = { now }, onOpen = { destination = it })
                        Tab.BILLING -> BillingScreen(AppUiState(loading = false), Modifier.padding(insets), {}, {}, {})
                        Tab.SCHEDULE -> ScheduleHome(schedule, Modifier.padding(insets), {}, {}, {}, {},
                            todayProvider = { now.toLocalDate() }, nowProvider = { now.toLocalTime() })
                    }
                }
            }
        } }
        compose.onNodeWithTag("my_EXAMS").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(MyDestination.EXAMS, destination) }
        preview("glass-home-light")
        compose.onNodeWithText("资费").performTouchInput { click() }.assertIsSelected()
        compose.onNodeWithTag("metric_可用流量").assertIsDisplayed()
        preview("glass-billing")
        compose.onNodeWithText("课表").performClick().assertIsSelected()
        compose.onNodeWithTag("agenda_course_0_1").assertIsDisplayed()
        preview("glass-today")
        compose.onNodeWithTag("schedule_mode").performClick()
        compose.onNodeWithText("今日").assertIsDisplayed()
        preview("glass-week")
        compose.runOnIdle { local.preferences = local.preferences.copy(themeMode = AppThemeMode.DARK, preset = WallpaperPreset.LAVENDER) }
        preview("glass-week-dark")
        compose.onNodeWithTag("schedule_mode").performClick()
        preview("glass-today-dark")
        compose.onNodeWithText("我的").performClick().assertIsSelected()
        compose.onNodeWithTag("my_APPEARANCE").performScrollTo().performTouchInput { click() }
        compose.runOnIdle { assertEquals(MyDestination.APPEARANCE, destination) }
        preview("glass-home-dark")
        if (InstrumentationRegistry.getArguments().getString("gxzSavePreview") == "true") captureGlassMotion()
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("课表").performClick()
            compose.mainClock.advanceTimeBy(112)
            compose.onNodeWithText("资费").performClick()
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithText("我的").performClick()
            compose.mainClock.advanceTimeBy(900)
            compose.onNodeWithText("我的").assertIsSelected()
            compose.onNodeWithTag("my_EXAMS").assertIsDisplayed()
        } finally { compose.mainClock.autoAdvance = true }
    }

    private fun captureGlassMotion() {
        val dock = compose.onNodeWithTag("app_dock")
        val row = compose.onNodeWithTag("my_APPEARANCE")
        fun frames(node: SemanticsNodeInteraction, prefix: String, count: Int) {
            repeat(count) { index ->
                compose.mainClock.advanceTimeBy(16)
                val image = node.captureToImage().asAndroidBitmap()
                File(context.getExternalFilesDir(null), "$prefix-$index.png").outputStream().use {
                    image.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
        }
        compose.mainClock.autoAdvance = false
        try {
            row.performTouchInput { down(center) }
            frames(row, "press", 17)
            row.performTouchInput { up() }
            frames(row, "release", 25)
            for (tab in Tab.entries) {
                compose.onNodeWithText(tab.title).performTouchInput { click() }
                frames(dock, "tab-${tab.ordinal}", 36)
            }
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun glassBendsTheWallpaperAtBothEdgesButKeepsTheCentreAligned() {
        val preferences = WallpaperPreferences(liquidGlassEnabled = true, themeMode = AppThemeMode.LIGHT)
        compose.runOnUiThread { WallpaperTestActivity.scene = {
            GongXiaoZhuTheme(preferences) {
                val source = rememberScheduleBackdrop()
                Box(Modifier.size(200.dp, 120.dp).testTag("refraction")) {
                    androidx.compose.foundation.Canvas(Modifier.matchParentSize().recordScheduleBackdrop(source)) {
                        drawRect(Color.Black)
                        fun stripe(start: Int, width: Int, color: Color) = drawRect(color,
                            androidx.compose.ui.geometry.Offset(start.dp.toPx(), 0f),
                            androidx.compose.ui.geometry.Size(width.dp.toPx(), size.height))
                        stripe(12, 11, Color.Red)
                        stripe(177, 11, Color.Red)
                        stripe(71, 4, Color.Blue)
                    }
                    CompositionLocalProvider(LocalGlassBackdrop provides source) {
                        Box(Modifier.matchParentSize().glass(gxz))
                    }
                }
            }
        } }
        val pixels = compose.onNodeWithTag("refraction").captureToImage().toPixelMap()
        fun at(dp: Int) = pixels[pixels.width * dp / 200, pixels.height / 2]
        // A plain translucent fill would leave both edge probes grey.
        for (x in listOf(3, 197)) assertTrue("edge $x ${at(x)}", at(x).red - at(x).green > .3f)
        assertTrue(at(73).blue - at(73).green > .3f)
        for (x in listOf(69, 77)) assertTrue(abs(at(x).blue - at(x).green) < .1f)
    }

    @Test fun glassBlursOnlyThePhotoInsideTheCardAndHonoursTransparencyLimits() {
        val stripes = Bitmap.createBitmap(240, 360, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until width) for (y in 0 until height) setPixel(x, y,
                if (x % 8 < 4) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
        val local = WallpaperState().apply {
            image = stripes.asImageBitmap()
            preferences = WallpaperPreferences(mode = WallpaperMode.PHOTO, photoName = "wallpaper.jpg", photoBlurDp = 0,
                themeMode = AppThemeMode.LIGHT, liquidGlassEnabled = true)
        }
        compose.runOnUiThread { WallpaperTestActivity.scene = {
            GongXiaoZhuTheme(local.preferences) {
                Box(Modifier.size(240.dp, 360.dp).testTag("lens")) {
                    AppBackdrop(local) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(200.dp, 180.dp).glass(gxz), contentAlignment = Alignment.Center) {
                                Text("保持清晰", Modifier.background(Color.White).testTag("ink"), color = Color.Black)
                            }
                        }
                    }
                }
            }
        } }
        val frame = compose.onNodeWithTag("lens")
        val foreground = compose.onNodeWithTag("ink").captureToImage().asAndroidBitmap()
        fun variation(row: Float): Float {
            val bitmap = frame.captureToImage().asAndroidBitmap()
            val y = (bitmap.height * row).toInt()
            val range = bitmap.width / 5 until bitmap.width * 4 / 5
            return range.sumOf { x -> abs(android.graphics.Color.red(bitmap.getPixel(x, y)) -
                android.graphics.Color.red(bitmap.getPixel(x - 1, y))) }.toFloat() / range.count()
        }
        val outside = variation(.1f)
        assertTrue(outside > 1f)
        assertTrue(variation(.35f) < outside * .15f)
        compose.runOnIdle { local.preferences = local.preferences.withOpacity(0) }
        assertEquals(outside, variation(.35f), 1f)
        compose.runOnIdle { local.preferences = local.preferences.withOpacity(100) }
        assertEquals(0f, variation(.35f), .1f)
        assertTrue(foreground.sameAs(compose.onNodeWithTag("ink").captureToImage().asAndroidBitmap()))
    }

    @Test fun landscapeAtDoubleFontScaleKeepsPreviewCompactAndChoicesOperable() {
        show(2f)
        val before = store.loadPreferences()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        try {
            assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
            compose.waitUntil(10000) {
                !state.busy &&
                    compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            }
            assertEquals(before, state.preferences)
            compose.onNodeWithTag("wallpaper_preview").assertIsDisplayed()
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val sample = compose.onNodeWithTag("wallpaper_preview").fetchSemanticsNode().boundsInRoot
            assertTrue("Landscape preview must leave room for settings", sample.height < root.height * .55f)
            preview("appearance-refined-landscape-double-font-preview")
            compose.onNodeWithTag("appearance_combo_NIGHT").performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntil(5000) { !state.busy && store.loadPreferences().themeMode == AppThemeMode.DARK }
            compose.onNodeWithTag("appearance_combo_NIGHT").assertIsSelected()
            compose.onNodeWithTag("theme_mode_LIGHT").performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntil(5000) { !state.busy && store.loadPreferences().themeMode == AppThemeMode.LIGHT }
            compose.onNodeWithTag("accent_BLUE").performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntil(5000) { !state.busy && store.loadPreferences().accentPreset == AccentPreset.BLUE }
            preview("appearance-refined-landscape-double-font-colors")
            compose.onNodeWithTag("card_transparency_100").performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntil(5000) { !state.busy && store.loadPreferences().cardOpacityPercent == 0 }
            compose.onNodeWithTag("card_transparency_100").assertIsSelected()
            preview("appearance-refined-landscape-double-font-100")
        } finally {
            assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_0))
            compose.waitUntil(10000) {
                !state.busy && compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            }
        }
    }

    @Test fun blurPreviewsImmediatelyPersistsOnReleaseAndRollsBackOnSaveFailure() {
        store.import(Uri.fromFile(image()))
        show()
        assertEquals(12, state.preferences.photoBlurDp)
        compose.onNodeWithTag("wallpaper_blur").performScrollTo()
            .assertContentDescriptionEquals("图片模糊")
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(24f) }
        compose.waitUntil { !state.busy }
        compose.onNodeWithTag("wallpaper_blur").assert(
            SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "24"))
        assertEquals(24, WallpaperStore(context).loadPreferences().photoBlurDp)
        val before = settings.readBytes()
        assertTrue(blockedWrite.mkdir()); File(blockedWrite, "blocked").writeText("fictional failure")
        compose.runOnIdle { state.previewBlur(0f) }
        assertEquals(0, state.preferences.photoBlurDp)
        compose.runOnIdle { state.saveBlur() }
        compose.waitUntil { !state.busy }
        assertEquals(24, state.preferences.photoBlurDp)
        assertNotNull(state.message)
        assertArrayEquals(before, settings.readBytes())
        compose.runOnIdle { state.previewCardOpacity(88f) }
        compose.runOnIdle { state.saveCardOpacity() }
        compose.waitUntil { !state.busy }
        assertEquals(96, state.preferences.cardOpacityPercent)
        assertArrayEquals(before, settings.readBytes())
    }

    @Test fun failedPhotoCommitKeepsOldImageAndCorruptionIsNotSilentlyOverwritten() {
        val old = store.importPhoto(Uri.fromFile(image()), WallpaperPreferences()).first
        val oldImage = File(context.noBackupFilesDir, old.photoName!!).readBytes()
        val before = settings.readBytes()
        assertTrue(blockedWrite.mkdir()); File(blockedWrite, "blocked").writeText("fictional failure")
        assertThrows(Exception::class.java) { store.importPhoto(Uri.fromFile(image(android.graphics.Color.RED)), old) }
        assertArrayEquals(before, settings.readBytes())
        assertArrayEquals(oldImage, File(context.noBackupFilesDir, old.photoName).readBytes())
        unblock()
        settings.writeText("fictional invalid settings")
        show()
        assertEquals("fictional invalid settings", settings.readText())
        assertNotNull(state.message)
        assertArrayEquals(oldImage, File(context.noBackupFilesDir, old.photoName).readBytes())
        compose.onNodeWithTag("wallpaper_preset_MINT").performScrollTo().performClick()
        compose.waitUntil { !state.busy }
        assertEquals(WallpaperPreset.MINT, store.loadPreferences().preset)
    }

    @Test fun unreadablePhotoDoesNotEraseItsReferenceOrFile() {
        val preferences = store.importPhoto(Uri.fromFile(image()), WallpaperPreferences()).first
        val photo = File(context.noBackupFilesDir, preferences.photoName!!)
        photo.writeText("fictional damaged image")
        val before = settings.readBytes()
        show()
        assertNull(state.image)
        assertNotNull(state.message)
        assertArrayEquals(before, settings.readBytes())
        assertEquals("fictional damaged image", photo.readText())
    }

    @Test fun systemColorsFollowChangesRefreshOnReturnAndNullKeepsPreviousPalette() {
        val manager = WallpaperManager.getInstance(InstrumentationRegistry.getInstrumentation().context)
        fun set(color: Int) {
            val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            automation.adoptShellPermissionIdentity("android.permission.SET_WALLPAPER")
            try { manager.setBitmap(bitmap, null, true, WallpaperManager.FLAG_SYSTEM) }
            finally { automation.dropShellPermissionIdentity(); bitmap.recycle() }
        }
        set(android.graphics.Color.RED)
        show()
        compose.onNodeWithTag("wallpaper_mode_SYSTEM_COLORS").performScrollTo().performClick()
        compose.waitUntil(10000) { !state.busy && state.systemColors?.firstOrNull()?.red?.let { it > .8f } == true }
        val red = state.systemColors
        compose.runOnIdle { state.acceptSystemColors(null) }
        assertEquals(red, state.systemColors)
        assertTrue(state.systemColorsUnavailable)
        set(android.graphics.Color.GREEN)
        compose.waitUntil(10000) { state.systemColors?.firstOrNull()?.green?.let { it > .8f } == true }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        val previous = state.systemColors
        set(android.graphics.Color.BLUE)
        assertEquals(previous, state.systemColors)
        // Wallpaper changes can recreate a stopped Activity. Bring its task to the front as a
        // real launcher return would, instead of asking ActivityScenario to resume a stale instance.
        InstrumentationRegistry.getInstrumentation().startActivitySync(
            Intent(context, WallpaperTestActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        // A wallpaper change may schedule another recreation while resuming. The
        // previous state's colour can already be blue before the replacement UI exists.
        compose.waitUntil(10000) {
            state.systemColors?.firstOrNull()?.blue?.let { it > .8f } == true &&
                runCatching { compose.onNodeWithTag("appearance_panel").isDisplayed() }.getOrDefault(false)
        }
        preview("wallpaper-system-colors")
    }

    @Test fun renderedPhotoBlurSoftensBackgroundButNotForeground() {
        val bitmap = Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until width) for (y in 0 until height) setPixel(x, y,
                if (x % 8 < 4) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
        val local = WallpaperState().apply {
            image = bitmap.asImageBitmap()
            preferences = WallpaperPreferences(mode = WallpaperMode.PHOTO, photoBlurDp = 0, photoName = "wallpaper.jpg")
        }
        compose.runOnUiThread { WallpaperTestActivity.scene = { GongXiaoZhuTheme {
            Box(Modifier.size(200.dp, 400.dp)) {
                WallpaperBackground(local, Modifier.fillMaxSize().testTag("blur_background"))
                Text("前景保持清晰", Modifier.align(Alignment.Center).background(Color.White).testTag("foreground"), color = Color.Black)
            }
        } } }
        fun contrast(): Float {
            val pixels = compose.onNodeWithTag("blur_background").captureToImage().asAndroidBitmap()
            val y = pixels.height / 4
            return (11 until pixels.width - 10).sumOf { x -> abs(android.graphics.Color.red(pixels.getPixel(x, y)) -
                android.graphics.Color.red(pixels.getPixel(x - 1, y))) }.toFloat() / (pixels.width - 21)
        }
        val original = contrast()
        val foreground = compose.onNodeWithTag("foreground").captureToImage().asAndroidBitmap()
        compose.runOnIdle { local.preferences = local.preferences.copy(photoBlurDp = 24) }
        assertTrue("Gaussian blur must visibly soften the image", contrast() < original * .25f)
        compose.onNodeWithTag("foreground").assertIsDisplayed()
        assertTrue("Foreground pixels must not be blurred", foreground.sameAs(
            compose.onNodeWithTag("foreground").captureToImage().asAndroidBitmap()))
        preview("wallpaper-photo-blur")
    }

    @Test fun maximumTransparencyRevealsMoreWallpaperWhileTextStaysOpaque() {
        val bitmap = Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888).apply {
            val canvas = android.graphics.Canvas(this)
            canvas.drawColor(android.graphics.Color.rgb(20, 55, 100))
            canvas.drawRect(100f, 0f, 200f, 400f, android.graphics.Paint().apply {
                color = android.graphics.Color.rgb(245, 205, 125)
            })
        }
        val local = WallpaperState().apply {
            image = bitmap.asImageBitmap()
            preferences = WallpaperPreferences(mode = WallpaperMode.PHOTO, photoBlurDp = 0,
                photoName = "wallpaper.jpg", themeMode = AppThemeMode.LIGHT, cardOpacityPercent = 84)
        }
        compose.runOnUiThread { WallpaperTestActivity.scene = { GongXiaoZhuTheme(local.preferences) {
            AppBackdrop(local) {
                val palette = gxz
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(Modifier.padding(24.dp).fillMaxWidth().glass(palette)
                        .testTag("transparency_sample").padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("考试与成绩", Modifier.fillMaxWidth(), color = palette.ink)
                        Text("背景更通透，文字保持清晰", Modifier.fillMaxWidth(), color = palette.inkSoft)
                        Spacer(Modifier.height(72.dp))
                    }
                }
            }
        } } }
        fun wallpaperDifference(): Float {
            val pixels = compose.onNodeWithTag("transparency_sample").captureToImage().toPixelMap()
            val y = (pixels.height * .8f).toInt()
            return abs(pixels[(pixels.width * .25f).toInt(), y].luminance() -
                pixels[(pixels.width * .75f).toInt(), y].luminance())
        }
        for (mode in listOf(AppThemeMode.LIGHT, AppThemeMode.DARK)) {
            compose.runOnIdle { local.preferences = local.preferences.copy(themeMode = mode, cardOpacityPercent = 84) }
            val previous = wallpaperDifference()
            preview("transparency-${mode.name}-16")
            compose.runOnIdle { local.preferences = local.preferences.copy(cardOpacityPercent = 50) }
            val atFifty = wallpaperDifference()
            assertTrue("50% must reveal noticeably more wallpaper than 16%", atFifty > previous * 2f)
            preview("transparency-${mode.name}-50")
            compose.runOnIdle { local.preferences = local.preferences.copy(cardOpacityPercent = 0) }
            assertTrue("100% must reveal more wallpaper than 50%", wallpaperDifference() > atFifty * 1.25f)
            compose.onNodeWithText("背景更通透，文字保持清晰").assertIsDisplayed()
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { get ->
                    val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    assertTrue(get(results)); assertFalse(results.single().hasVisualOverflow)
                    assertEquals(1f, results.single().layoutInput.style.color.alpha, .001f)
                }
            preview("transparency-${mode.name}-100")
        }
    }

    @Test fun everyTransparencyUsesOneUniformFillAcrossTheWholeCard() {
        val useGlass = androidx.compose.runtime.mutableStateOf(false)
        val bitmap = Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(20, 55, 100))
            android.graphics.Canvas(this).drawRect(100f, 0f, 200f, 400f, android.graphics.Paint().apply {
                color = android.graphics.Color.rgb(245, 205, 125)
            })
        }
        val local = WallpaperState().apply {
            image = bitmap.asImageBitmap()
            preferences = WallpaperPreferences(mode = WallpaperMode.PHOTO, photoBlurDp = 0,
                photoName = "wallpaper.jpg", themeMode = AppThemeMode.LIGHT)
        }
        compose.runOnUiThread { WallpaperTestActivity.scene = { GongXiaoZhuTheme(local.preferences) {
            AppBackdrop(local) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    // Reference: the chosen fill painted exactly once, without an elevation layer.
                    val surface = if (useGlass.value) Modifier.glass(gxz) else Modifier.clip(CardShape)
                        .background(gxz.glass).border(.7.dp, gxz.glassEdge, CardShape)
                    Column(Modifier.padding(24.dp).fillMaxWidth().then(surface)
                        .testTag("uniform_partial_card").padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("考试与成绩", Modifier.fillMaxWidth(), color = gxz.ink)
                        Text("卡片通透度连续变化", Modifier.fillMaxWidth(), color = gxz.inkSoft)
                        Spacer(Modifier.height(72.dp))
                    }
                }
            }
        } } }
        val failures = mutableListOf<String>()
        for (mode in listOf(AppThemeMode.LIGHT, AppThemeMode.DARK)) {
            for (transparency in 0..100 step 2) {
                compose.runOnIdle {
                    local.preferences = local.preferences.copy(themeMode = mode, cardOpacityPercent = 100 - transparency)
                    useGlass.value = false
                }
                val reference = compose.onRoot().captureToImage().asAndroidBitmap()
                compose.runOnIdle { useGlass.value = true }
                val actual = compose.onRoot().captureToImage().asAndroidBitmap()
                if (transparency in listOf(0, 2, 4, 16, 32, 34, 36, 50, 66, 80, 98, 100)) {
                    preview("uniform-partial-${mode.name}-$transparency")
                }
                val bounds = compose.onNodeWithTag("uniform_partial_card").fetchSemanticsNode().boundsInRoot
                var different = 0
                for (fx in listOf(.1f, .3f, .5f, .7f, .9f)) {
                    for (fy in listOf(.1f, .25f, .5f, .75f, .9f)) {
                        val x = (bounds.left + bounds.width * fx).toInt()
                        val y = (bounds.top + bounds.height * fy).toInt()
                        val expected = reference.getPixel(x, y)
                        val rendered = actual.getPixel(x, y)
                        if (listOf(0, 8, 16).any { shift ->
                            abs(((expected shr shift) and 255) - ((rendered shr shift) and 255)) > 1
                        }) different++
                    }
                }
                if (different > 0) failures += "$mode $transparency%: $different interior samples differ from a single fill"
                reference.recycle(); actual.recycle()
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun fullyTransparentCardsKeepOnlyTheirOriginalOutline() {
        val decorate = androidx.compose.runtime.mutableStateOf(true)
        val bitmap = Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(20, 55, 100))
            android.graphics.Canvas(this).drawRect(100f, 0f, 200f, 400f, android.graphics.Paint().apply {
                color = android.graphics.Color.rgb(245, 205, 125)
            })
        }
        val local = WallpaperState().apply {
            image = bitmap.asImageBitmap()
            preferences = WallpaperPreferences(mode = WallpaperMode.PHOTO, photoBlurDp = 0,
                photoName = "wallpaper.jpg", themeMode = AppThemeMode.LIGHT, cardOpacityPercent = 0)
        }
        compose.runOnUiThread { WallpaperTestActivity.scene = { GongXiaoZhuTheme(local.preferences) {
            AppBackdrop(local) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(Modifier.padding(24.dp).fillMaxWidth()
                        .then(if (decorate.value) Modifier.glass(gxz) else Modifier)
                        .testTag("uniform_transparency_card").padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("考试与成绩", Modifier.fillMaxWidth(), color = gxz.ink)
                        Text("文字与图标外，背景统一透明", Modifier.fillMaxWidth(), color = gxz.inkSoft)
                        Spacer(Modifier.height(72.dp))
                    }
                }
            }
        } } }
        for (mode in listOf(AppThemeMode.LIGHT, AppThemeMode.DARK)) {
            compose.runOnIdle { local.preferences = local.preferences.copy(themeMode = mode); decorate.value = false }
            val reference = compose.onRoot().captureToImage().asAndroidBitmap()
            compose.runOnIdle { decorate.value = true }
            val actual = compose.onRoot().captureToImage().asAndroidBitmap()
            preview("uniform-transparency-${mode.name}-100")
            val bounds = compose.onNodeWithTag("uniform_transparency_card").fetchSemanticsNode().boundsInRoot
            val centerX = (bounds.left + bounds.width * .25f).toInt()
            val centerY = (bounds.top + bounds.height * .8f).toInt()
            assertEquals("$mode card center must reveal the unchanged backdrop", reference.getPixel(centerX, centerY), actual.getPixel(centerX, centerY))
            listOf(.1f, .3f, .5f, .7f, .9f).forEach { fraction ->
                val sampleX = (bounds.left + bounds.width * fraction).toInt()
                val sampleY = (bounds.top + bounds.height * .8f).toInt()
                assertEquals("$mode card interior must match the backdrop at ${fraction * 100}%",
                    reference.getPixel(sampleX, sampleY), actual.getPixel(sampleX, sampleY))
            }
            var outlinePixels = 0
            for (y in 0 until reference.height) for (x in 0 until reference.width) {
                if (reference.getPixel(x, y) != actual.getPixel(x, y)) {
                    assertTrue("$mode changed pixels must stay inside the card outline",
                        x >= bounds.left && x < bounds.right && y >= bounds.top && y < bounds.bottom)
                    outlinePixels++
                }
            }
            assertTrue("$mode original hairline outline must remain visible", outlinePixels > 0)
        }
    }

    private fun preview(name: String) {
        context.getExternalFilesDir(null)?.resolve("$name.png")?.outputStream()?.use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
