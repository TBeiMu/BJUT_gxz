package io.github.tbeimu.gongxiaozhu.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.lerp
import org.junit.Assert.*
import org.junit.Test

class WallpaperPreferencesTest {
    @Test fun strongerTransparencyKeepsOldAppearanceAndSecondaryTextReadable() {
        fun contrast(a: Color, b: Color): Float {
            val first = a.luminance()
            val second = b.luminance()
            return (maxOf(first, second) + .05f) / (minOf(first, second) + .05f)
        }
        for (dark in listOf(false, true)) {
            val original = appearancePalette(WallpaperPreferences(), dark)
            for (opacity in 84..100) {
                val legacy = appearancePalette(WallpaperPreferences(cardOpacityPercent = opacity), dark)
                assertEquals(original.inkSoft, legacy.inkSoft)
                // Compose stores sRGB alpha in 8 bits.
                assertEquals(opacity / 100f, legacy.glass.alpha, .002f)
            }
            for (opacity in 50..83) {
                val previous = appearancePalette(WallpaperPreferences(cardOpacityPercent = opacity), dark)
                assertEquals(lerp(original.inkSoft, original.ink, (84 - opacity) / 34f * .3f), previous.inkSoft)
            }
            for (opacity in 50..100) {
                val veil = if (dark) Color(0xFF0F1115).copy(alpha = .62f) else Color(0xFFF5F5F5).copy(alpha = .5f)
                assertEquals(veil, wallpaperPhotoVeil(opacity, dark))
            }
            // Worst photo under each theme, including the wallpaper readability veil.
            for (opacity in 0..83) {
                val backdrop = wallpaperPhotoVeil(opacity, dark).compositeOver(if (dark) Color.White else Color.Black)
                val palette = appearancePalette(WallpaperPreferences(cardOpacityPercent = opacity), dark)
                val card = palette.glass.compositeOver(backdrop)
                assertTrue("Primary ink must remain legible at $opacity% opacity", contrast(palette.ink, card) >= 4.5f)
                assertTrue("Secondary ink must remain legible at $opacity% opacity", contrast(palette.inkSoft, card) >= 4.5f)
                assertEquals(1f, palette.ink.alpha, .001f)
                assertEquals(1f, palette.inkSoft.alpha, .001f)
                assertEquals(original.glassStrong, palette.glassStrong)
                assertEquals(original.accent, palette.accent)
            }
        }
    }

    @Test fun migrationPreservesAnExistingPhotoWithoutAddingBlur() {
        val migrated = WallpaperPreferences.migrated(true)
        assertEquals(WallpaperMode.PHOTO, migrated.mode)
        assertEquals(0, migrated.photoBlurDp)
        assertEquals("wallpaper.jpg", migrated.photoName)
        assertEquals(WallpaperPreferences(), WallpaperPreferences.migrated(false))
    }

    @Test fun allModesPresetsAndBlurLimitsRoundTrip() {
        for (mode in WallpaperMode.entries) for (preset in WallpaperPreset.entries)
            for (theme in AppThemeMode.entries) for (accent in AccentPreset.entries)
                for (blur in listOf(0, 12, 24)) for (opacity in listOf(0, 2, 26, 50, 70, 80, 84, 92, 96, 98, 99, 100)) {
                    val preferences = WallpaperPreferences(mode = mode, preset = preset, photoBlurDp = blur,
                        photoName = "wallpaper-00000000-0000-0000-0000-000000000000.jpg",
                        themeMode = theme, accentPreset = accent, cardOpacityPercent = opacity)
                    assertEquals(preferences, WallpaperPreferences.decode(WallpaperPreferences.encode(preferences)))
                }
    }

    @Test fun oldWallpaperSettingsLoadWithDefaultAppearanceAndSystemModeFollowsInput() {
        val old = """{"schemaVersion":1,"mode":"PRESET","preset":"MINT","photoBlurDp":5,"photoName":null}"""
        val migrated = WallpaperPreferences.decode(old.encodeToByteArray())
        assertEquals(AppThemeMode.SYSTEM, migrated.themeMode)
        assertEquals(AccentPreset.VERMILION, migrated.accentPreset)
        assertEquals(96, migrated.cardOpacityPercent)
        assertFalse(migrated.liquidGlassEnabled)
        assertFalse(AppThemeMode.SYSTEM.isDark(false))
        assertTrue(AppThemeMode.SYSTEM.isDark(true))
        assertFalse(AppThemeMode.LIGHT.isDark(true))
        assertTrue(AppThemeMode.DARK.isDark(false))
    }

    @Test fun glassTextKeepsContrastOnExtremePhotosAndAllSixPresets() {
        for (dark in listOf(false, true)) {
            val photo = glassPhotoVeil(dark).compositeOver(if (dark) Color.White else Color.Black)
            val colors = WallpaperPreset.entries.flatMap { liquidLights(it, null, dark) }
            for (background in colors + photo) for (opacity in 0..100 step 2) {
                val palette = appearancePalette(WallpaperPreferences(liquidGlassEnabled = true,
                    mode = if (background == photo) WallpaperMode.PHOTO else WallpaperMode.PRESET,
                    liquidOpacityPercent = opacity), dark)
                val card = palette.glass.compositeOver(background)
                for (ink in listOf(palette.ink, palette.inkSoft, palette.inkFaint)) {
                    val a = ink.luminance()
                    val b = card.luminance()
                    assertTrue("$ink on $card", (maxOf(a, b) + .05f) / (minOf(a, b) + .05f) >= 4.5f)
                }
            }
        }
    }

    @Test fun courseGlassPreservesDistinctColoursAndLegibleLabels() {
        for (dark in listOf(false, true)) {
            val tones = List(10) { courseTone(it, dark) }
            val backgrounds = WallpaperPreset.entries.flatMap { liquidLights(it, null, dark) } +
                glassPhotoVeil(dark).compositeOver(if (dark) Color.White else Color.Black)
            for (past in listOf(false, true)) {
                assertEquals(10, tones.map { it.glassTint(dark, past) }.distinct().size)
                for (tone in tones + overlapTone(dark)) {
                    val tint = tone.glassTint(dark, past)
                    assertTrue(tint.alpha in 0.5f..0.8f)
                    for (wallpaper in backgrounds) {
                        val surface = tint.copy(alpha = tint.alpha * .86f).compositeOver(wallpaper)
                        val text = tone.text.copy(alpha = .89f).compositeOver(surface).luminance()
                        val base = surface.luminance()
                        val contrast = (maxOf(text, base) + .05f) / (minOf(text, base) + .05f)
                        assertTrue("$contrast on $surface with $tint", contrast >= 4.5f)
                    }
                }
            }
        }
    }

    @Test fun liquidGlassPreferenceAndExistingOpacityRoundTripAcrossThemes() {
        for (dark in listOf(false, true)) for (opacity in listOf(0, 4, 50, 96, 100)) {
            val preferences = WallpaperPreferences(liquidGlassEnabled = true).withOpacity(opacity)
            val restored = WallpaperPreferences.decode(WallpaperPreferences.encode(preferences))
            assertEquals(preferences, restored)
            val palette = appearancePalette(restored, dark)
            assertTrue(palette.liquidGlassEnabled)
            assertEquals(opacity / 100f, palette.glass.alpha, .002f)
            assertEquals(.48f, palette.glassDock.alpha, .002f)
            assertEquals(1f, palette.glassStrong.alpha, .002f)
        }
        val paper = WallpaperPreferences(cardOpacityPercent = 78)
        val liquid = paper.copy(liquidGlassEnabled = true)
        assertEquals(42, liquid.activeOpacity)
        assertEquals(78, liquid.withOpacity(10).copy(liquidGlassEnabled = false).activeOpacity)
        assertEquals(WallpaperPreferences(), liquid.withOpacity(10).restoredDefault())
        assertThrows(IllegalArgumentException::class.java) { liquid.copy(liquidOpacityPercent = 101).validate() }
    }

    @Test fun restoringDefaultRetainsPhotoAndItsBlur() {
        val photo = WallpaperPreferences(mode = WallpaperMode.PHOTO, preset = WallpaperPreset.PINK,
            photoBlurDp = 7, photoName = "wallpaper.jpg", themeMode = AppThemeMode.DARK,
            accentPreset = AccentPreset.BLUE, cardOpacityPercent = 88)
        val restored = photo.restoredDefault()
        assertEquals(WallpaperMode.PRESET, restored.mode)
        assertEquals(WallpaperPreset.BLUE_CYAN, restored.preset)
        assertEquals(AppThemeMode.SYSTEM, restored.themeMode)
        assertEquals(AccentPreset.VERMILION, restored.accentPreset)
        assertEquals(96, restored.cardOpacityPercent)
        assertEquals(photo.photoName, restored.photoName)
        assertEquals(7, restored.photoBlurDp)
    }

    @Test fun invalidSettingsAndPathsCannotAddressOtherPrivateFiles() {
        for (path in listOf("../accounts.json", "accounts.json", "D:/private.jpg", "/private.jpg", "wallpaper.jpg/../secret")) {
            assertThrows(IllegalArgumentException::class.java) { WallpaperPreferences(photoName = path).validate() }
        }
        assertThrows(IllegalArgumentException::class.java) { WallpaperPreferences(photoBlurDp = -1).validate() }
        assertThrows(IllegalArgumentException::class.java) { WallpaperPreferences(photoBlurDp = 25).validate() }
        for (opacity in listOf(-1, 101)) assertThrows(IllegalArgumentException::class.java) {
            WallpaperPreferences(cardOpacityPercent = opacity).validate()
        }
        assertThrows(IllegalArgumentException::class.java) { WallpaperPreferences(schemaVersion = 2).validate() }
        assertThrows(IllegalArgumentException::class.java) { WallpaperPreferences(mode = WallpaperMode.PHOTO).validate() }
    }

    @Test fun malformedOversizedAndUnknownConfigurationIsRejected() {
        for (value in listOf("not json", "{\"mode\":\"UNKNOWN\"}", "{\"photoBlurDp\":1.5}", "{\"schemaVersion\":2}")) {
            assertThrows(Exception::class.java) { WallpaperPreferences.decode(value.encodeToByteArray()) }
        }
        assertThrows(IllegalArgumentException::class.java) { WallpaperPreferences.decode(ByteArray(16 * 1024 + 1)) }
        assertThrows(Exception::class.java) { WallpaperPreferences.decode(byteArrayOf(0xff.toByte())) }
    }
}
