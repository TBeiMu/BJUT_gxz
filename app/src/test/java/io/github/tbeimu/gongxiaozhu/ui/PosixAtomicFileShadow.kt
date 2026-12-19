package io.github.tbeimu.gongxiaozhu.ui

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Give AtomicFile's real disk writes Android's replacing-rename semantics on Windows. */
@Implements(AtomicFile::class)
class PosixAtomicFileShadow {
    companion object {
        @JvmStatic
        @Implementation
        fun rename(source: File, destination: File) {
            if (destination.isDirectory && !destination.delete()) {
                throw IOException("Cannot replace a non-empty directory")
            }
            Files.move(source.toPath(), destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
