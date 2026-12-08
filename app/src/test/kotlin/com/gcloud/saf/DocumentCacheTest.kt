package com.gcloud.saf

import com.gcloud.R
import com.gcloud.UserFacingFileNotFound
import com.gcloud.failurePresentation
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.FakeDriveGateway
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

        val failure = assertThrows(UserFacingFileNotFound::class.java) {
            runBlocking { cache.open("scope", item, drive) { null } }
        }

        assertEquals(R.string.error_space, failure.failurePresentation().detail)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }
}
