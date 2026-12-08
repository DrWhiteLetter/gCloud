package com.gcloud

import android.os.storage.StorageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gcloud.saf.NoStageSpace
import com.gcloud.saf.WriteStage
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WriteStageAccountingTest {
    @Test
    fun truncationAndDeletionReturnPreviouslyChargedSpace() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "stage-test-").toFile()
        try {
            val storage = requireNotNull(context.getSystemService(StorageManager::class.java))
            val stage = WriteStage(directory, storage)
            val first = stage.file("first")
            val second = stage.file("second")
            val third = stage.file("third")
            val fileLimit = WriteStage.FILE_LIMIT
            fun resize(file: java.io.File, size: Long) =
                stage.appendCopyBytes(file, size) { RandomAccessFile(file, "rw").use { it.setLength(size) } }

            resize(first, fileLimit)
            resize(second, fileLimit)
            assertThrows(NoStageSpace::class.java) { resize(third, 1) }
            assertThrows(NoStageSpace::class.java) { resize(first, fileLimit + 1) }

            stage.truncate(first)
            resize(third, fileLimit)
            assertEquals(fileLimit, third.length())
            stage.delete(second)
            resize(first, 1)
            assertEquals(1L, first.length())
        } finally {
            directory.deleteRecursively()
        }
    }
}
