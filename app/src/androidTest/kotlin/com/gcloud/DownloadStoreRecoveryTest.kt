package com.gcloud

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gcloud.icloud.DownloadResume
import com.gcloud.icloud.DriveGateway
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.FakeDriveGateway
import com.gcloud.icloud.ROOT_ID
import com.gcloud.icloud.TransferProgress
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DownloadStoreRecoveryTest {
    @Test
    fun interruptedDownloadCanResumeOnlyForItsAccountAndRevision() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = kotlin.io.path.createTempDirectory(target.cacheDir.toPath(), "download-test-").toFile()
        val context = object : ContextWrapper(target) {
            override fun getCacheDir(): File = directory
        }
        try {
            val item = DriveItem("item", "Report.txt", 8, false, revision = "version-1")
            val drive = object : DriveGateway by FakeDriveGateway() {
                override suspend fun downloadResumable(
                    item: DriveItem,
                    parentId: String?,
                    destination: OutputStream,
                    resume: DownloadResume?,
                    onValidator: (String) -> Unit,
                    progress: (TransferProgress) -> Unit,
                ) {
                    onValidator("fixture-validator")
                    destination.write(byteArrayOf(1, 2, 3))
                    throw IOException("test interruption")
                }
            }
            try {
                DownloadStore(context).download(drive, item, "account-a", ROOT_ID, {}) {}
                fail("Expected the interrupted transfer to fail")
            } catch (_: IOException) {
                val reopened = DownloadStore(context)
                reopened.prune()
                assertTrue(reopened.canResume(item, "account-a"))
                assertFalse(reopened.canResume(item, "account-b"))
                assertFalse(reopened.canResume(item.copy(revision = "version-2"), "account-a"))
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
