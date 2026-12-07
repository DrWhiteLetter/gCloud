package com.gcloud

import android.content.Context
import android.os.ParcelFileDescriptor
import android.net.Uri
import androidx.core.content.FileProvider
import com.gcloud.icloud.ByteRange
import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.DriveGateway
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.TransferProgress
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class DownloadFileProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (uri.pathSegments.firstOrNull() != "offline") return super.openFile(uri, mode)
        val app = requireNotNull(context).applicationContext as GCloudApplication
        return app.offline.openGranted(uri, mode) { super.openFile(uri, mode) }
    }
}

internal data class LocalDownload(val uri: Uri, val name: String)
internal class DownloadSpaceException : IOException()

/** Called on the I/O dispatcher, with at most one transfer or cache mutation at a time. */
internal class DownloadStore(private val context: Context) {
    private val root = File(context.cacheDir, "drive-downloads")
    private val staging = File(root, "partial")
    private val ready = File(root, "ready")
    private val authority = "${context.packageName}.downloads"
    private data class Partial(val id: String, val item: DriveItem, val file: File)
    @Volatile private var partial: Partial? = null

    fun prune() {
        partial = null
        delete(staging)
        pruneReady()
    }

    private fun pruneReady() {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        ready.listFiles().orEmpty().filter { it.lastModified() < cutoff }.forEach(::remove)
    }

    fun canResume(item: DriveItem): Boolean = partial?.item == item

    suspend fun download(
        drive: DriveGateway,
        item: DriveItem,
        progress: (TransferProgress) -> Unit,
    ): LocalDownload {
        val revisionBound = drive.supportsRevisionRanges && item.revision != null && item.size > 0
        val previous = partial?.takeIf { revisionBound && it.item == item && it.file.length() in 1 until item.size }
        partial = null
        if (previous == null) delete(staging)
        pruneReady()
        val knownSize = item.size.coerceAtLeast(0)
        val offset = previous?.file?.length() ?: 0L
        val remaining = knownSize - offset
        if (knownSize > QUOTA_BYTES) throw DownloadSpaceException()
        val existing = ready.listFiles().orEmpty().sortedBy { it.lastModified() }.toMutableList()
        var used = existing.sumOf { entry -> entry.listFiles().orEmpty().sumOf { it.length() } }
        while (existing.isNotEmpty() &&
            (existing.size >= MAX_FILES || used > QUOTA_BYTES - knownSize || root.usableSpace < remaining + RESERVE_BYTES)
        ) {
            val oldest = existing.removeAt(0)
            used -= oldest.listFiles().orEmpty().sumOf { it.length() }
            remove(oldest)
        }

        val id = previous?.id ?: UUID.randomUUID().toString()
        val work = File(staging, id)
        if ((!work.isDirectory && !work.mkdirs()) || (!ready.isDirectory && !ready.mkdirs())) {
            delete(work)
            throw IOException("Downloadordner fehlt")
        }
        val name = safeDownloadFileName(item.name)
        val temporary = File(work, name)
        val target = File(ready, id)
        val available = (root.usableSpace - RESERVE_BYTES).coerceAtLeast(0)
        val quota = QUOTA_BYTES - used - offset
        if (remaining > minOf(available, quota)) {
            delete(work)
            throw DownloadSpaceException()
        }

        var committed = false
        try {
            val job = currentCoroutineContext()
            val limit = minOf(available, quota)
            FileOutputStream(temporary, offset > 0).use { file ->
                var written = 0L
                val output = object : OutputStream() {
                    override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        job.ensureActive()
                        if (length > limit - written) throw DownloadSpaceException()
                        file.write(bytes, offset, length)
                        written += length
                    }
                }
                if (revisionBound) {
                    progress(TransferProgress(offset, knownSize))
                    drive.downloadRevision(item, output, ByteRange(offset, knownSize - 1)) { update ->
                        progress(TransferProgress(offset + update.bytes, knownSize))
                    }
                    if (written != remaining) throw IOException("Download unvollständig")
                } else {
                    drive.download(item.id, output) { update ->
                        if ((update.total ?: 0) > limit) throw DownloadSpaceException()
                        progress(update)
                    }
                }
            }
            job.ensureActive()
            if (!work.renameTo(target)) throw IOException("Download konnte nicht abgelegt werden")
            val result = LocalDownload(FileProvider.getUriForFile(context, authority, File(target, name)), name)
            committed = true
            return result
        } catch (failure: Exception) {
            if (revisionBound && temporary.length() in 1 until knownSize &&
                (failure is CancellationException || failure is IOException && failure !is DriveConflict && failure !is DownloadSpaceException)
            ) partial = Partial(id, item, temporary)
            throw failure
        } finally {
            if (!committed) {
                if (partial?.id != id) delete(work)
                delete(target)
            }
        }
    }

    fun clear() {
        partial = null
        ready.listFiles().orEmpty().forEach(::remove)
        delete(root)
    }

    private fun remove(directory: File) {
        directory.listFiles().orEmpty().forEach { file ->
            val uri = FileProvider.getUriForFile(context, authority, file)
            context.revokeUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        delete(directory)
    }

    private fun delete(file: File) {
        if (file.exists() && !file.deleteRecursively()) throw IOException("Lokale Dateien konnten nicht entfernt werden")
    }

    private companion object {
        const val QUOTA_BYTES = 8L * 1024 * 1024 * 1024
        const val RESERVE_BYTES = 32L * 1024 * 1024
        const val MAX_FILES = 64
        const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    }
}

internal fun safeDownloadFileName(name: String): String {
    val clean = name.replace(Regex("""[\p{Cntrl}\p{Cf}/\\]"""), "_").trim()
        .trimStart('.').ifBlank { "Datei" }
    if (clean.encodeToByteArray().size <= 240) return clean
    val extension = clean.substringAfterLast('.', "")
        .takeIf { it.matches(Regex("[a-zA-Z0-9]{1,16}")) && it != clean }
    val stem = extension?.let { clean.removeSuffix(".$it") } ?: clean
    return stem.take(55).trimEnd().trimEnd('.') + extension?.let { ".$it" }.orEmpty()
}
