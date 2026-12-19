package io.github.tbeimu.gongxiaozhu.ui

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLegacyBitmap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], shadows = [WallpaperStoreCancellationTest.EncodingBitmap::class, PosixAtomicFileShadow::class])
class WallpaperStoreCancellationTest {
    @get:Rule val temporary = TemporaryFolder()

    @After fun resetEncodingCallback() { EncodingBitmap.afterCompression = null }

    @Test fun cancelledRequestDoesNotOpenThePhotoOrChangeSavedPreferences() {
        val fixture = Fixture(temporary.newFolder())
        val request = WallpaperImportRequest().apply { cancel() }
        shadowOf(fixture.context.contentResolver).registerInputStreamSupplier(fixture.uri) {
            error("A cancelled request must not open the source")
        }

        assertThrows(CancellationException::class.java) {
            fixture.store.importPhoto(fixture.uri, WallpaperPreferences(), request)
        }

        assertNull(request.committedPreferences)
        fixture.assertOriginalIntact()
    }

    @Test fun cancellationWhileReadingPreservesTheOldPhotoAndAllowsANewImport() {
        val fixture = Fixture(temporary.newFolder())
        val request = WallpaperImportRequest()
        var read = false
        val stream = object : ByteArrayInputStream(fixture.imageBytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, length)
                if (count > 0) { read = true; request.cancel() }
                return count
            }
        }
        shadowOf(fixture.context.contentResolver).registerInputStream(fixture.uri, stream)

        assertThrows(CancellationException::class.java) {
            fixture.store.importPhoto(fixture.uri, WallpaperPreferences(), request)
        }

        assertTrue(read)
        assertNull(request.committedPreferences)
        fixture.assertOriginalIntact()
        fixture.assertNewImportSucceeds()
    }

    @Test fun cancellationAfterJpegEncodingDeletesOnlyTheNewFileAndRecyclesItsBitmap() {
        val fixture = Fixture(temporary.newFolder())
        val request = WallpaperImportRequest()
        var encoded: Bitmap? = null
        EncodingBitmap.afterCompression = { bitmap -> encoded = bitmap; request.cancel() }
        fixture.registerPhoto()

        assertThrows(CancellationException::class.java) {
            fixture.store.importPhoto(fixture.uri, WallpaperPreferences(), request)
        }

        assertNotNull(encoded)
        assertTrue(requireNotNull(encoded).isRecycled)
        assertNull(request.committedPreferences)
        fixture.assertOriginalIntact()
        EncodingBitmap.afterCompression = null
        fixture.assertNewImportSucceeds()
    }

    private class Fixture(private val directory: File) {
        val context: Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getNoBackupFilesDir(): File = directory
        }
        val store = WallpaperStore(context)
        val uri: Uri = Uri.parse("content://wallpaper-test/photo")
        val imageBytes = imageBytes()
        private val oldName = "wallpaper-00000000-0000-0000-0000-000000000001.jpg"
        private val previous = WallpaperPreferences(mode = WallpaperMode.PHOTO, photoName = oldName,
            photoBlurDp = 7, themeMode = AppThemeMode.DARK, accentPreset = AccentPreset.BLUE)
        private val oldPhoto = File(directory, oldName)
        private val preferencesFile = File(directory, "wallpaper.json")
        private val savedBytes: ByteArray

        init {
            oldPhoto.writeBytes(imageBytes)
            store.save(previous)
            savedBytes = preferencesFile.readBytes()
        }

        fun registerPhoto() {
            shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(imageBytes))
        }

        fun assertOriginalIntact() {
            assertEquals(previous, store.loadPreferences())
            assertArrayEquals(savedBytes, preferencesFile.readBytes())
            assertArrayEquals(imageBytes, oldPhoto.readBytes())
            assertEquals(setOf(oldName), photoFiles())
        }

        fun assertNewImportSucceeds() {
            registerPhoto()
            val request = WallpaperImportRequest()
            val (next, bitmap) = store.importPhoto(uri, WallpaperPreferences(), request)
            request.cancel()
            try {
                assertEquals(next, request.committedPreferences)
                // Read the actual committed bytes before AtomicFile.openRead can discard a stale .new.
                assertArrayEquals(WallpaperPreferences.encode(next), preferencesFile.readBytes())
                assertFalse(File(directory, "wallpaper.json.new").exists())
                assertEquals(next, store.loadPreferences())
                assertNotEquals(oldName, next.photoName)
                assertEquals(previous.copy(photoBlurDp = 12, photoName = next.photoName), next)
                assertEquals(setOf(next.photoName), photoFiles())
                assertFalse(oldPhoto.exists())
                assertFalse(bitmap.isRecycled)
                assertTrue(File(directory, requireNotNull(next.photoName)).length() > 0)
            } finally { bitmap.recycle() }
        }

        private fun photoFiles(): Set<String> = directory.listFiles().orEmpty()
            .filter { it.name.startsWith("wallpaper-") }.map { it.name }.toSet()

        private fun imageBytes(): ByteArray {
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try {
                return ByteArrayOutputStream().use { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                }
            } finally { bitmap.recycle() }
        }
    }

    /** Test-only pause at the real encoder boundary; production needs no test callbacks. */
    @Implements(Bitmap::class)
    class EncodingBitmap : ShadowLegacyBitmap() {
        @Implementation
        override fun compress(format: Bitmap.CompressFormat, quality: Int, output: OutputStream): Boolean {
            val result = super.compress(format, quality, output)
            if (format == Bitmap.CompressFormat.JPEG) afterCompression?.invoke(realBitmap)
            return result
        }

        companion object { var afterCompression: ((Bitmap) -> Unit)? = null }
    }
}
