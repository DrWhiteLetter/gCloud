package com.gcloud.saf

import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.FakeDriveGateway
import java.io.FileNotFoundException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DocumentCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun rejectsDownloadBeforeStagingWhenFreeSpaceIsTooLow() {
        val directory = folder.newFolder()
        val cache = DocumentCache(directory) { 64L * 1024 * 1024 - 1 }
        val item = DriveItem("item", "test.bin", 512 * 1024, false)
        val drive = FakeDriveGateway()

        val failure = assertThrows(FileNotFoundException::class.java) {
            runBlocking { cache.open("scope", item, drive) { null } }
        }

        assertTrue(failure.message.orEmpty().contains("Zu wenig Speicher"))
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }
}
