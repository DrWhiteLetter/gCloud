package com.gcloud

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Local F03 probe. The system picker exposes synthetic content only. */
class ProbeDocumentsProvider : DocumentsProvider() {
    private val store by lazy { KeystoreSessionStore(requireNotNull(context), "probe") }
    private val demoStore get() = (requireNotNull(context).applicationContext as GCloudApplication).sessionStore

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        if (store.load() != null || demoSignedIn()) {
            cursor.addMapped(mapOf(
                Root.COLUMN_ROOT_ID to ROOT_DOCUMENT,
                Root.COLUMN_DOCUMENT_ID to ROOT_DOCUMENT,
                Root.COLUMN_TITLE to "gCloud MS0",
                Root.COLUMN_FLAGS to 0,
            ))
        }
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply {
            when (documentId) {
                ROOT_DOCUMENT -> {
                    if (store.load() == null && !demoSignedIn()) throw FileNotFoundException()
                    rootRow(this)
                }
                TEST_FILE, SLOW_FILE, DEMO_FILE -> fileRow(this, documentId, dataFor(documentId))
                else -> throw FileNotFoundException()
            }
        }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply {
            if (parentDocumentId != ROOT_DOCUMENT) throw FileNotFoundException()
            store.load()?.let { value ->
                val contents = contents(value)
                fileRow(this, TEST_FILE, contents)
                fileRow(this, SLOW_FILE, contents)
            }
            if (demoSignedIn()) fileRow(this, DEMO_FILE, demoContents)
        }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        signal?.throwIfCanceled()
        val data = dataFor(documentId)
        if (documentId == SLOW_FILE) {
            val cancellation = CountDownLatch(1)
            signal?.setOnCancelListener { cancellation.countDown() }
            try {
                cancellation.await(750, TimeUnit.MILLISECONDS)
                signal?.throwIfCanceled()
                throw FileNotFoundException("MS0 fixture timeout")
            } finally {
                signal?.setOnCancelListener(null)
            }
        }
        signal?.throwIfCanceled()
        val (read, write) = ParcelFileDescriptor.createReliablePipe()
        // The entire synthetic fixture is smaller than the pipe buffer.
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(data) }
            signal?.throwIfCanceled()
        } catch (failure: Exception) {
            read.close()
            throw failure
        }
        return read
    }

    private fun demoSignedIn(): Boolean = try {
        demoStore.load() == DEMO_SESSION
    } catch (_: UnreadableSessionException) {
        false
    }

    private fun dataFor(id: String): ByteArray = when (id) {
        TEST_FILE, SLOW_FILE -> contents(store.load() ?: throw FileNotFoundException("Keine lokale Testsitzung"))
        DEMO_FILE -> if (demoSignedIn()) demoContents else throw FileNotFoundException("Keine Demo-Sitzung")
        else -> throw FileNotFoundException()
    }

    private fun rootRow(cursor: MatrixCursor) = cursor.addMapped(mapOf(
        Document.COLUMN_DOCUMENT_ID to ROOT_DOCUMENT,
        Document.COLUMN_DISPLAY_NAME to "gCloud MS0",
        Document.COLUMN_MIME_TYPE to Document.MIME_TYPE_DIR,
        Document.COLUMN_FLAGS to 0,
    ))

    private fun fileRow(cursor: MatrixCursor, id: String, contents: ByteArray) = cursor.addMapped(mapOf(
        Document.COLUMN_DOCUMENT_ID to id,
        Document.COLUMN_DISPLAY_NAME to when (id) {
            TEST_FILE -> "ms0.txt"
            SLOW_FILE -> "ms0-zeitlimit.txt"
            else -> "ms1-sitzung.txt"
        },
        Document.COLUMN_MIME_TYPE to "text/plain",
        Document.COLUMN_SIZE to contents.size.toLong(),
        Document.COLUMN_FLAGS to 0,
    ))

    private fun contents(value: String): ByteArray = when (value) {
        "initial" -> "gCloud MS0 initial\n".encodeToByteArray()
        "rotated" -> "gCloud MS0 rotated\n".encodeToByteArray()
        else -> throw FileNotFoundException("Unbekannte Testsitzung")
    }

    private fun MatrixCursor.addMapped(values: Map<String, Any>) =
        addRow(columnNames.map { values[it] }.toTypedArray())

    companion object {
        const val AUTHORITY = "com.gcloud.ms0.documents"
        private const val ROOT_DOCUMENT = "root"
        private const val TEST_FILE = "fixture"
        private const val SLOW_FILE = "timeout"
        private const val DEMO_FILE = "demo-session"
        private val demoContents = "gCloud MS1 Demo-Sitzung aktiv\n".encodeToByteArray()
        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS)
        private val DOCUMENT_COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS)
    }
}
