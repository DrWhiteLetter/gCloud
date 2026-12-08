package com.gcloud

import com.gcloud.icloud.DownloadResume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadCheckpointTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun recoversOnlyAnIncompleteMatchingCheckpointAfterReopening() {
        val directory = folder.newFolder()
        val first = DownloadCheckpoint(directory)
        first.content.writeText("abc")
        assertNull(first.read("account-and-revision", 6))
        first.record("account-and-revision", "\"asset\"")

        val reopened = DownloadCheckpoint(directory)
        assertEquals(DownloadResume(3, "\"asset\""), reopened.read("account-and-revision", 6))
        assertNull(reopened.read("another-account-or-revision", 6))
        assertNull(reopened.read("account-and-revision", 3))
        reopened.content.delete()
        assertNull(reopened.read("account-and-revision", 6))
    }
}
