package com.gcloud.saf

import android.content.ClipDescription
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.os.ProxyFileDescriptorCallback
import android.webkit.MimeTypeMap
import com.gcloud.GCloudApplication
import com.gcloud.R
import com.gcloud.icloud.ByteRange
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ROOT_ID
import com.gcloud.icloud.ReauthenticationRequired
import com.gcloud.icloud.WebAccessRequired
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout

class DriveDocumentsProvider : DocumentsProvider() {
    private val app get() = requireNotNull(context).applicationContext as GCloudApplication
    private val access get() = app.saf
    private val drive get() = app.backend.drive
    private val writes get() = app.safWrites
    private val transfers = Semaphore(2)
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val proxyHandler by lazy {
        val thread = HandlerThread("gCloud SAF seek").apply { start() }
        Handler(thread.looper)
    }

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: ROOT_COLUMNS).apply {
            access.localRoot()?.let { root ->
                row(mapOf(
                    Root.COLUMN_ROOT_ID to root,
                    Root.COLUMN_DOCUMENT_ID to root,
                    Root.COLUMN_TITLE to rootTitle,
                    Root.COLUMN_ICON to R.mipmap.gcloud_launcher,
                    Root.COLUMN_FLAGS to (Root.FLAG_SUPPORTS_IS_CHILD or if (SafWrites.supported) Root.FLAG_SUPPORTS_CREATE else 0),
                ))
            }
        }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = request {
        val item = resolve(it, documentId)
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply {
            documentRow(documentId, item, writes.writable(it), writes.lookup(it, documentId))
        }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        request { root ->
            val parent = indexed(root, parentDocumentId)
            val children = drive.listFolder(parent.remote).distinctBy(DriveItem::id)
            val ids = access.index.records(root, parent.remote, children.map(DriveItem::id))
            val staged = writes.children(root, parent.remote)
            val writable = writes.writable(root)
            val committed = staged.filter { it.state == WriteState.Done }.associateBy(PendingWrite::remote)
            MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply {
                for (child in children.sortedWith(compareBy<DriveItem> { !it.isFolder }.thenBy { it.name.lowercase(Locale.ROOT) })) {
                    val entry = committed[child.id]
                    documentRow(entry?.id ?: ids.getValue(child.id), child, writable, entry)
                }
                for (entry in staged.filter { it.state != WriteState.Done }) {
                    documentRow(entry.id, entry.asItem(), writable, entry)
                }
                setNotificationUri(app.contentResolver,
                    DocumentsContract.buildChildDocumentsUri(access.authority, parentDocumentId))
            }
        }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = try {
        parentDocumentId != documentId && request { root -> pathTo(root, parentDocumentId, documentId) != null }
    } catch (_: IOException) {
        false
    }

    override fun findDocumentPath(parentDocumentId: String?, childDocumentId: String): DocumentsContract.Path = request { root ->
        val path = pathTo(root, parentDocumentId ?: root, childDocumentId)
            ?: throw FileNotFoundException("Der Ordnerpfad ist nicht mehr verfügbar.")
        DocumentsContract.Path(root.takeIf { parentDocumentId == null }, path)
    }

    private suspend fun pathTo(root: String, base: String, document: String): List<String>? {
        var current = indexed(root, document)
        val visited = linkedSetOf<String>()
        while (visited.size < MAX_TREE_DEPTH && visited.add(current.id)) {
            if (current.id == base) return visited.toList().asReversed()
            val parent = access.index.parent(root, current) ?: break
            // Confirm every edge remotely before permitting a tree grant to cover the child.
            val staged = writes.lookup(root, current.id)
            if (staged?.state != null && staged.state != WriteState.Done) {
                if (staged.parent != parent.remote) break
            } else if (drive.listFolder(parent.remote).none { it.id == current.remote }) break
            current = parent
        }
        return null
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String = request { root ->
        val folder = resolve(root, parentDocumentId)
        if (!folder.isFolder || !folder.manageable || mimeType == Document.MIME_TYPE_DIR) {
            throw FileNotFoundException("In diesem Ordner kann hier keine Datei angelegt werden.")
        }
        writes.create(root, folder.id, mimeType, displayName, drive.listFolder(folder.id))
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode == "r") return openSeekable(documentId, signal)
        var opened: ParcelFileDescriptor? = null
        try {
            return request(signal, timeout = TRANSFER_TIMEOUT_MS) { root ->
                val record = indexed(root, documentId)
                val parent = access.index.parent(root, record) ?: throw FileNotFoundException("Zielordner fehlt.")
                val folder = resolve(root, parent.id)
                if (!folder.isFolder || !folder.manageable) throw FileNotFoundException("Dieser Ordner ist schreibgeschützt.")
                val local = writes.lookup(root, documentId)?.takeUnless { it.state == WriteState.Done }
                val item = if (local == null) resolveFile(root, documentId, "*/*") else null
                if (item?.manageable == false) throw FileNotFoundException("Diese Datei ist schreibgeschützt.")
                writes.open(root, folder.id, documentId, item, local?.mime ?: requireNotNull(item).mimeType(), mode) {
                    resolve(root, documentId)
                }.also {
                    opened = it
                    signal?.throwIfCanceled()
                }
            }
        } catch (failure: Exception) {
            runCatching { opened?.closeWithError("Schreibzugriff abgebrochen.") }
            throw failure
        }
    }

    override fun openTypedDocument(
        documentId: String, mimeTypeFilter: String, opts: Bundle?, signal: CancellationSignal?,
    ): AssetFileDescriptor {
        if (mimeTypeFilter != STREAM_MIME) {
            return AssetFileDescriptor(openSeekable(documentId, signal, mimeTypeFilter), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        }
        val (root, item) = request(signal) { root ->
            val stage = writes.lookup(root, documentId)
            if (stage != null && stage.state != WriteState.Done) throw FileNotFoundException("Die Datei wird noch lokal gespeichert.")
            root to resolveFile(root, documentId, "*/*")
        }
        signal?.throwIfCanceled()
        val (reader, writer) = ParcelFileDescriptor.createReliablePipe()
        workers.launch {
            try {
                access.read(signal, abort = { runCatching { writer.closeWithError("Dateiübertragung abgebrochen.") } }) { current ->
                    if (current != root) throw FileNotFoundException("Die gCloud-Sitzung wurde gewechselt.")
                    withTimeout(TRANSFER_TIMEOUT_MS) {
                        transfers.withPermit { drive.download(item.id, ParcelFileDescriptor.AutoCloseOutputStream(writer)) }
                    }
                }
                writer.close()
            } catch (failure: Exception) {
                runCatching { writer.closeWithError(publicMessage(failure)) }
            }
        }
        return AssetFileDescriptor(reader, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun getDocumentStreamTypes(documentId: String, mimeTypeFilter: String): Array<String>? =
        if (mimeTypeFilter == STREAM_MIME) {
            try {
                request { root ->
                    val entry = writes.lookup(root, documentId)
                    if (entry != null && entry.state != WriteState.Done) throw FileNotFoundException()
                    resolveFile(root, documentId, "*/*")
                }
                arrayOf(STREAM_MIME)
            } catch (_: IOException) {
                null
            }
        } else super.getDocumentStreamTypes(documentId, mimeTypeFilter)

    private fun openSeekable(document: String, signal: CancellationSignal?, mimeFilter: String = "*/*"): ParcelFileDescriptor {
        var opened: ParcelFileDescriptor? = null
        try {
            return request(signal, timeout = TRANSFER_TIMEOUT_MS) { root ->
                val local = writes.lookup(root, document)?.takeUnless { it.state == WriteState.Done }
                if (local != null) {
                    if (!ClipDescription.compareMimeTypes(local.mime, mimeFilter)) throw FileNotFoundException("Unpassender Dateityp.")
                    val staged = writes.stagedFile(local)?.let { file ->
                        try {
                            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                        } catch (_: FileNotFoundException) {
                            null
                        }
                    }
                    if (staged != null) {
                        opened = staged
                        signal?.throwIfCanceled()
                        return@request staged
                    }
                    if (writes.lookup(root, document)?.state != WriteState.Done) {
                        throw FileNotFoundException("Die Arbeitskopie ist noch nicht verfügbar.")
                    }
                }
                val item = resolveFile(root, document, mimeFilter)
                val fd = if (drive.supportsRevisionRanges && item.revision != null && item.size > 0) {
                    proxy(root, item)
                } else {
                    transfers.withPermit { access.cache.open(root, item, drive) { resolve(root, document) } }
                }
                opened = fd
                signal?.throwIfCanceled()
                fd
            }
        } catch (failure: Exception) {
            opened?.close()
            throw failure
        }
    }

    private fun proxy(root: String, item: DriveItem): ParcelFileDescriptor {
        val storage = requireNotNull(app.getSystemService(StorageManager::class.java))
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize(): Long = item.size

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                if (offset < 0 || size < 0) throw ErrnoException("read", OsConstants.EINVAL)
                if (offset >= item.size || size == 0) return 0
                val count = minOf(size.toLong(), data.size.toLong(), item.size - offset, MAX_PROXY_READ.toLong()).toInt()
                if (count == 0) return 0
                return try {
                    request { current ->
                        if (current != root) throw FileNotFoundException()
                        var position = 0
                        val output = object : OutputStream() {
                            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

                            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                                if (length > count - position) throw IOException("Ungültige Range-Länge")
                                buffer.copyInto(data, position, offset, offset + length)
                                position += length
                            }
                        }
                        drive.downloadRevision(item, output, ByteRange(offset, offset + count - 1)) {}
                        if (position != count) throw IOException("Unvollständige Range-Antwort")
                        position
                    }
                } catch (_: IOException) {
                    throw ErrnoException("read", OsConstants.EIO)
                }
            }

            override fun onRelease() = Unit
        }
        return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, proxyHandler)
    }

    private suspend fun resolve(root: String, id: String): DriveItem {
        writes.lookup(root, id)?.takeUnless { it.state == WriteState.Done }?.let { return it.asItem() }
        val document = indexed(root, id)
        if (document.remote == ROOT_ID) return DriveItem(ROOT_ID, rootTitle, 0, true)
        // The last known parent handles standard iCloud items without relying on the less
        // consistent item-details endpoint. The exact remote ID still determines the identity.
        val child = try {
            document.parent?.let { parent -> drive.listFolder(parent).firstOrNull { it.id == document.remote } }
        } catch (_: ProtocolFailure) {
            null
        }
        if (child != null) return child
        return drive.findItem(document.remote) ?: throw FileNotFoundException("Das Dokument ist nicht mehr verfügbar.")
    }

    private fun indexed(root: String, id: String): IndexedDocument {
        val local = writes.lookup(root, id) ?: return access.index.document(root, id)
        val remote = local.remote?.takeIf { local.state == WriteState.Done } ?: local.id
        return IndexedDocument(id, remote, local.parent)
    }

    private fun PendingWrite.asItem(): DriveItem = DriveItem(id, name, size, false)

    private suspend fun resolveFile(root: String, id: String, mime: String): DriveItem {
        val item = resolve(root, id)
        if (item.isFolder || !ClipDescription.compareMimeTypes(item.mimeType(), mime)) {
            throw FileNotFoundException("Dieses Dokument kann so nicht geöffnet werden.")
        }
        return item
    }

    private fun <T> request(signal: CancellationSignal? = null, timeout: Long = QUERY_TIMEOUT_MS, action: suspend (String) -> T): T =
        try {
            runBlocking(Dispatchers.IO) { withTimeout(timeout) { access.read(signal, action = action) } }
        } catch (failure: TimeoutCancellationException) {
            throw FileNotFoundException(publicMessage(failure))
        } catch (failure: CancellationException) {
            throw FileNotFoundException("Die gCloud-Sitzung wurde beendet.")
        } catch (failure: OperationCanceledException) {
            throw failure
        } catch (failure: IOException) {
            throw FileNotFoundException(publicMessage(failure))
        } catch (failure: RuntimeException) {
            throw FileNotFoundException(publicMessage(failure))
        }

    private fun publicMessage(failure: Exception): String = when (failure) {
        is ReauthenticationRequired -> "Bitte in gCloud erneut anmelden."
        is WebAccessRequired -> "Bitte den iCloud-Webzugriff in gCloud prüfen."
        is TimeoutCancellationException -> "iCloud hat zu lange nicht geantwortet."
        is NoStageSpace -> failure.message.orEmpty()
        is FileNotFoundException -> failure.message ?: "Das Dokument ist nicht verfügbar."
        else -> "gCloud konnte den Dateizugriff nicht abschließen."
    }

    private val rootTitle get() = if (com.gcloud.BuildConfig.DEBUG) "gCloud Demo Drive" else "gCloud iCloud Drive"

    private fun MatrixCursor.documentRow(id: String, item: DriveItem, writable: Boolean, entry: PendingWrite? = null) = row(mapOf(
        Document.COLUMN_DOCUMENT_ID to id,
        Document.COLUMN_DISPLAY_NAME to item.name,
        Document.COLUMN_MIME_TYPE to (entry?.mime?.takeUnless { entry.state == WriteState.Done } ?: item.mimeType()),
        Document.COLUMN_FLAGS to if (writable) documentFlags(item, entry) else 0,
        Document.COLUMN_SIZE to item.size.takeIf { it >= 0 && !item.isFolder },
        Document.COLUMN_LAST_MODIFIED to item.modifiedAt?.toEpochMilli(),
    ))

    private fun documentFlags(item: DriveItem, entry: PendingWrite?): Int {
        if (!item.manageable) return 0
        if (item.isFolder) return Document.FLAG_DIR_SUPPORTS_CREATE
        return if (entry == null || entry.state == WriteState.Draft || entry.state == WriteState.Done) {
            Document.FLAG_SUPPORTS_WRITE
        } else 0
    }

    private fun DriveItem.mimeType(): String {
        if (isFolder) return Document.MIME_TYPE_DIR
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    private fun MatrixCursor.row(values: Map<String, Any?>) = addRow(columnNames.map { values[it] }.toTypedArray())

    companion object {
        private const val STREAM_MIME = "application/vnd.gcloud.stream"
        private const val QUERY_TIMEOUT_MS = 15_000L
        private const val TRANSFER_TIMEOUT_MS = 15 * 60_000L
        private const val MAX_PROXY_READ = 256 * 1024
        private const val MAX_TREE_DEPTH = 64
        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_ICON, Root.COLUMN_FLAGS)
        private val DOCUMENT_COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    }
}
