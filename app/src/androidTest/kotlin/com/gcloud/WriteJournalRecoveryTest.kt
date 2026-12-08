package com.gcloud

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gcloud.icloud.ROOT_ID
import com.gcloud.saf.DocumentIndex
import com.gcloud.saf.WriteJournal
import com.gcloud.saf.WriteState
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WriteJournalRecoveryTest {
    private lateinit var directory: File
    private lateinit var context: Context

    @Before
    fun createIsolatedStorage() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        directory = kotlin.io.path.createTempDirectory(target.cacheDir.toPath(), "journal-test-").toFile()
        context = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = directory
        }
    }

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun recoveryDistinguishesAReservedCommitFromAnUploadThatCanBeRetried() {
        val writing: String
        val uploading: String
        val committing: String
        WriteJournal(context).use { journal ->
            writing = journal.create("account-a", ROOT_ID, "A.txt", "text/plain", null).id
            uploading = journal.create("account-a", ROOT_ID, "B.txt", "text/plain", null).id
            committing = journal.create("account-a", ROOT_ID, "C.txt", "text/plain", "original").id
            assertTrue(journal.transition(writing, setOf(WriteState.Draft), WriteState.Writing))
            for (id in listOf(uploading, committing)) {
                assertTrue(journal.transition(id, setOf(WriteState.Draft), WriteState.Uploading, size = 12))
            }
            journal.reserve(committing, "cloud-item")
        }
        WriteJournal(context).use { journal ->
            journal.recover()
            assertEquals(WriteState.Interrupted, journal.get(writing)?.state)
            assertEquals(WriteState.Ready, journal.get(uploading)?.state)
            assertNull(journal.get(uploading)?.remote)
            assertEquals(WriteState.Uncertain, journal.get(committing)?.state)
            assertEquals("cloud-item", journal.get(committing)?.remote)
            assertEquals("original", journal.get(committing)?.original)
            assertFalse(journal.transition(committing, setOf(WriteState.Ready), WriteState.Uploading))
            assertTrue(journal.list("account-b").isEmpty())
        }
    }

    @Test
    fun reopeningTheDocumentIndexKeepsIdentityAcrossMoves() {
        val root: String
        val id: String
        DocumentIndex(context).use { index ->
            root = index.bind("account-a")
            index.records(root, ROOT_ID, listOf("destination"))
            id = index.records(root, ROOT_ID, listOf("document")).getValue("document")
            index.move("document", "destination")
        }
        DocumentIndex(context).use { index ->
            assertEquals("document", index.document(root, id).remote)
            assertEquals("destination", index.document(root, id).parent)
            assertEquals(listOf(ROOT_ID, "destination"), index.folderPath(root, "destination"))
            val newRoot = index.bind("account-b")
            assertFalse(newRoot == root)
        }
    }
}
