package com.gcloud

import com.gcloud.icloud.DriveGateway
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.FakeDriveGateway
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ROOT_ID
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineSnapshotTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun revisionBoundCopyMatchesSource() = runBlocking {
        val drive = FakeDriveGateway()
        val item = drive.listRoot().single { it.name == "known.txt" }
        val destination = folder.newFile()

        writeOfflineSnapshot(drive, item, destination)

        assertArrayEquals("Hello gCloud\n".encodeToByteArray(), destination.readBytes())
    }

    @Test
    fun fullDownloadRejectsRevisionChangedDuringTransfer() = runBlocking {
        val fake = FakeDriveGateway()
        val item = fake.listRoot().single { it.name == "known.txt" }
        val drive = object : DriveGateway by fake {
            override val supportsRevisionRanges = false
            override suspend fun findItem(itemId: String): DriveItem? {
                fake.rename(ROOT_ID, item, "geändert.txt")
                return fake.findItem(itemId)
            }
        }

        val failure = assertThrows(OfflineRevisionChanged::class.java) {
            runBlocking { writeOfflineSnapshot(drive, item, folder.newFile()) }
        }
        assertEquals("geändert.txt", failure.latest?.name)
    }

    @Test
    fun fullDownloadUsesParentMetadataWhenSingleItemLookupIsUnavailable() = runBlocking {
        val fake = FakeDriveGateway()
        val item = fake.listRoot().single { it.name == "known.txt" }
        val drive = object : DriveGateway by fake {
            override val supportsRevisionRanges = false
            override suspend fun findItem(itemId: String): DriveItem? = error("Unexpected single-item lookup")
        }
        val destination = folder.newFile()

        writeOfflineSnapshot(drive, item, destination, OfflineLocation(ROOT_ID, item.name))

        assertArrayEquals("Hello gCloud\n".encodeToByteArray(), destination.readBytes())
    }

    @Test
    fun rejectedFolderLookupUsesExactPathMatchForTheSnapshot() = runBlocking {
        val fake = FakeDriveGateway()
        val item = fake.listRoot().single { it.name == "known.txt" }
        val location = OfflineLocation("old-folder", "gCloudTest/known.txt")
        val drive = object : DriveGateway by fake {
            override val supportsRevisionRanges = false
            override suspend fun listFolder(folderId: String): List<DriveItem> =
                throw ProtocolFailure("Apple-Dienst HTTP 400", 400)
            override suspend fun findItemAtPath(path: String): DriveItem {
                assertEquals(location.path, path)
                return item
            }
            override suspend fun findItem(itemId: String): DriveItem? = error("Unexpected single-item lookup")
        }
        val destination = folder.newFile()

        assertEquals(item, drive.resolveOfflineItem(item.id, location))
        writeOfflineSnapshot(drive, item, destination, location)

        assertArrayEquals("Hello gCloud\n".encodeToByteArray(), destination.readBytes())
    }

    @Test
    fun pathLookupNeverSubstitutesAnotherFileAtTheSamePath() = runBlocking {
        val fake = FakeDriveGateway()
        val item = fake.listRoot().single { it.name == "known.txt" }
        val drive = object : DriveGateway by fake {
            override suspend fun findItemAtPath(path: String): DriveItem = item.copy(id = "replacement")
        }

        assertNull(drive.resolveOfflineItem("original", OfflineLocation(ROOT_ID, item.name)))
    }

    @Test
    fun fullDownloadStopsBeforeWritingBeyondAnnouncedSize() = runBlocking {
        val fake = FakeDriveGateway()
        val item = fake.listRoot().single { it.name == "known.txt" }.copy(size = 1)
        val drive = object : DriveGateway by fake {
            override val supportsRevisionRanges = false
        }
        val destination = folder.newFile()

        assertThrows(IOException::class.java) {
            runBlocking { writeOfflineSnapshot(drive, item, destination) }
        }
        assertEquals(0L, destination.length())
    }

    @Test
    fun budgetAccountsForPreviousSnapshotAndPhysicalSpace() {
        assertTrue(offlineFits(512, OFFLINE_BUDGET - 512, OFFLINE_RESERVE + 512))
        assertFalse(offlineFits(513, OFFLINE_BUDGET - 512, OFFLINE_RESERVE + 513))
        assertFalse(offlineFits(512, 0, OFFLINE_RESERVE + 511))
        assertFalse(offlineFits(OFFLINE_BUDGET + 1, 0, Long.MAX_VALUE))
    }
}
