package io.github.tbeimu.gongxiaozhu.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real picker callbacks and disk writes, isolated from the app's own appearance files. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w393dp-h852dp-xxhdpi", shadows = [PosixAtomicFileShadow::class])
class WallpaperImportUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    private val panelVisible = mutableStateOf(true)
    private val registry = PickerRegistry()
    private val owner = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = registry
    }
    private lateinit var directory: File
    private lateinit var context: Context
    private lateinit var store: WallpaperStore
    private lateinit var photo: File
    private lateinit var wallpaper: WallpaperState
    private val original = WallpaperPreferences(preset = WallpaperPreset.MINT, photoBlurDp = 20,
        themeMode = AppThemeMode.DARK, accentPreset = AccentPreset.VIOLET,
        cardOpacityPercent = 80, liquidGlassEnabled = true, liquidOpacityPercent = 34)

    @Before fun prepare() {
        directory = temporary.newFolder("wallpaper-data")
        context = object : ContextWrapper(compose.activity) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
        }
        store = WallpaperStore(context)
        store.save(original)
        photo = temporary.newFile("fictional-photo.png")
        Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.BLUE)
            try { photo.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { recycle() }
        }
    }

    @After fun finish() {
        if (::wallpaper.isInitialized) {
            compose.runOnIdle { panelVisible.value = false }
            compose.waitForIdle()
        }
    }

    private fun show() {
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalActivityResultRegistryOwner provides owner) {
                val state = rememberWallpaper()
                SideEffect { wallpaper = state }
                GongXiaoZhuTheme(state.preferences) {
                    CompositionLocalProvider(LocalReducedMotion provides true) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            if (panelVisible.value) WallpaperSettingsPanel(state)
                            else Text("已离开个性化", Modifier.testTag("other_page"))
                        }
                    }
                }
            }
        }
        waitUntilReady()
        compose.runOnIdle { assertEquals(original, wallpaper.preferences) }
    }

    private fun waitUntilReady() {
        try {
            compose.waitUntil(5000) { compose.runOnIdle { ::wallpaper.isInitialized && !wallpaper.busy } }
        } catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
            val files = savedFiles()
            throw AssertionError("busy=${wallpaper.busy}, message=${wallpaper.message}, " +
                "lifecycle=${compose.activity.lifecycle.currentState}, saved=${store.loadPreferences()}, files=$files", error)
        }
    }

    private fun choosePhoto(): Int {
        val launchesBefore = registry.launches.size
        if (wallpaper.preferences.photoName == null)
            compose.onNodeWithTag("wallpaper_mode_PHOTO").performScrollTo().performClick()
        else compose.onNodeWithText("更换壁纸").performScrollTo().performClick()
        return compose.runOnIdle {
            assertTrue(wallpaper.busy)
            assertEquals(launchesBefore + 1, registry.launches.size)
            registry.launches.last()
        }
    }

    private fun respond(requestCode: Int, result: Int, uri: Uri? = null) {
        compose.runOnIdle {
            assertTrue(registry.dispatchResult(requestCode, result, uri?.let { Intent().setData(it) }))
        }
    }

    private fun savedFiles() = directory.listFiles()!!.map { it.name }.sorted()

    private fun assertImported(): WallpaperPreferences {
        waitUntilReady()
        val saved = store.loadPreferences()
        assertNotNull(saved.photoName)
        assertEquals(original.copy(mode = WallpaperMode.PHOTO, photoBlurDp = 12, photoName = saved.photoName), saved)
        assertTrue(File(directory, saved.photoName!!).isFile)
        store.loadImage(saved)?.let { bitmap ->
            try { assertEquals(64, bitmap.width); assertEquals(64, bitmap.height) }
            finally { bitmap.recycle() }
        } ?: fail("已保存图片必须能重新读取")
        compose.runOnIdle {
            assertEquals(saved, wallpaper.preferences)
            assertNotNull(wallpaper.image)
            assertNull(wallpaper.message)
        }
        return saved
    }

    @Test fun pickerResultAfterLeavingAppearanceCannotWriteOrKeepControlsBusy() {
        show()
        val filesBefore = savedFiles()
        val settingsBefore = File(directory, "wallpaper.json").readBytes()
        val request = choosePhoto()

        compose.runOnIdle { panelVisible.value = false }
        compose.onNodeWithTag("appearance_panel").assertDoesNotExist()
        compose.onNodeWithTag("other_page").assertExists()
        waitUntilReady()
        respond(request, Activity.RESULT_OK, Uri.fromFile(photo))
        waitUntilReady()

        assertEquals(filesBefore, savedFiles())
        assertArrayEquals(settingsBefore, File(directory, "wallpaper.json").readBytes())
        assertEquals(original, store.loadPreferences())
        compose.runOnIdle {
            assertEquals(original, wallpaper.preferences)
            assertNull(wallpaper.image)
            assertFalse(wallpaper.busy)
        }
        compose.runOnIdle { panelVisible.value = true }
        compose.onNodeWithTag("wallpaper_mode_PHOTO").assertExists()
        compose.runOnIdle { assertFalse(wallpaper.busy) }
    }

    @Test fun cancelledPickerCanReopenAndRepeatedUriImportsWithSavedAppearance() {
        show()
        respond(choosePhoto(), Activity.RESULT_CANCELED)
        waitUntilReady()
        assertEquals(original, store.loadPreferences())

        val request = choosePhoto()
        // The system picker stops the Activity. Waiting for its selection remains valid.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertTrue(wallpaper.busy)
        respond(request, Activity.RESULT_OK, Uri.fromFile(photo))
        assertEquals(original, store.loadPreferences())
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        val first = assertImported()

        respond(choosePhoto(), Activity.RESULT_OK, Uri.fromFile(photo))
        val second = assertImported()
        assertNotEquals("同一 URI 的新选择仍应作为新的导入", first.photoName, second.photoName)
        assertFalse("新指针保存后清理上一代图片", File(directory, first.photoName!!).exists())
        assertEquals(listOf("wallpaper.json", second.photoName!!).sorted(), savedFiles())
    }

    private class PickerRegistry : ActivityResultRegistry() {
        val launches = mutableListOf<Int>()
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
            options: ActivityOptionsCompat?) {
            assertTrue(contract is ActivityResultContracts.PickVisualMedia)
            launches += requestCode
        }
    }
}
