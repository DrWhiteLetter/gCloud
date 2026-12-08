package com.gcloud

import android.content.Context
import android.os.ParcelFileDescriptor
import android.net.Uri
import androidx.core.content.FileProvider
import com.gcloud.icloud.DownloadResume
import com.gcloud.icloud.DownloadResumeRejected
import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ReauthenticationRequired
import com.gcloud.saf.digestKey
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
    private val checkpoint = DownloadCheckpoint(staging)

    fun prune() {
        if (staging.exists() && checkpoint.read() == null) delete(staging)
        pruneReady()
    }

    private fun pruneReady() {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        ready.listFiles().orEmpty().filter { it.lastModified() < cutoff }.forEach(::remove)
    }

    fun canResume(item: DriveItem, accountId: String?): Boolean =
        checkpointKey(item, accountId)?.let { checkpoint.read(it, item.size) } != null

    suspend fun download(
        drive: DriveGateway,
        item: DriveItem,
        accountId: String?,
        parentId: String?,
        onRestart: () -> Unit,
        progress: (TransferProgress) -> Unit,
    ): LocalDownload {
        val key = checkpointKey(item, accountId)
        val resume = key?.let { checkpoint.read(it, item.size) }
        return try {
            download(drive, item, key, parentId, resume, progress)
        } catch (_: DownloadResumeRejected) {
            if (resume == null) throw IOException("Download konnte nicht gestartet werden")
            onRestart()
            progress(TransferProgress(0, item.size))
            download(drive, item, key, parentId, null, progress)
        }
    }

    private suspend fun download(
        drive: DriveGateway,
        item: DriveItem,
        key: String?,
        parentId: String?,
        resume: DownloadResume?,
        progress: (TransferProgress) -> Unit,
    ): LocalDownload {
        if (resume == null) delete(staging)
        pruneReady()
        val knownSize = item.size.coerceAtLeast(0)
        val offset = resume?.offset ?: 0L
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

        if ((!staging.isDirectory && !staging.mkdirs()) || (!ready.isDirectory && !ready.mkdirs())) {
            throw IOException("Downloadordner fehlt")
        }
        val name = safeDownloadFileName(item.name)
        val target = File(ready, UUID.randomUUID().toString())
        val limit = minOf((root.usableSpace - RESERVE_BYTES).coerceAtLeast(0), QUOTA_BYTES - used - offset)
        if (remaining > limit) throw DownloadSpaceException()

        var committed = false
        var keepPartial = false
        try {
            val job = currentCoroutineContext()
            FileOutputStream(checkpoint.content, resume != null).use { file ->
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
                drive.downloadResumable(item, parentId, output, resume, { validator ->
                    if (key != null && resume == null) checkpoint.record(key, validator)
                }) { update ->
                    if ((update.total ?: 0) > limit) throw DownloadSpaceException()
                    progress(TransferProgress(offset + update.bytes, update.total?.plus(offset)))
                }
                if (resume != null && written != remaining) throw ProtocolFailure("Download unvollständig")
            }
            job.ensureActive()
            if (!target.mkdir() || !checkpoint.content.renameTo(File(target, name))) {
                throw IOException("Download konnte nicht abgelegt werden")
            }
            val result = LocalDownload(FileProvider.getUriForFile(context, authority, File(target, name)), name)
            committed = true
            return result
        } catch (failure: Exception) {
            val safeProtocolFailure = failure is ProtocolFailure && resume != null &&
                failure.httpStatus?.let { it in 400..599 } == true && checkpoint.content.length() == resume.offset
            keepPartial = key != null && (
                failure is CancellationException || failure is IOException &&
                    failure !is DownloadSpaceException && failure !is DriveConflict &&
                    failure !is DownloadResumeRejected && (failure !is ProtocolFailure || safeProtocolFailure) &&
                    failure !is ReauthenticationRequired
                ) && checkpoint.read(key, item.size) != null
            throw failure
        } finally {
            if (!keepPartial) delete(staging)
            if (!committed) delete(target)
        }
    }

    fun clear() {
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

private fun checkpointKey(item: DriveItem, accountId: String?): String? {
    val revision = item.revision ?: return null
    if (accountId == null || item.size <= 0) return null
    return digestKey(listOf(accountId, item.id, revision, item.size.toString()).joinToString("") { "${it.length}:$it" })
}

internal class DownloadCheckpoint(private val directory: File) {
    val content = File(directory, "content")
    private val metadata = File(directory, "checkpoint")

    fun read(key: String? = null, size: Long? = null): DownloadResume? {
        val offset = content.length()
        if (offset <= 0 || size != null && offset >= size || metadata.length() !in 1..1024 ||
            System.currentTimeMillis() - content.lastModified() > 24 * 60 * 60 * 1000L
        ) return null
        val lines = try {
            metadata.readLines()
        } catch (_: IOException) {
            return null
        }
        if (lines.size != 2 || key != null && lines[0] != key || lines[1].isBlank()) return null
        return DownloadResume(offset, lines[1])
    }

    fun record(key: String, validator: String) {
        val pending = File(directory, "checkpoint.new")
        try {
            FileOutputStream(pending).use {
                it.write("$key\n$validator".encodeToByteArray())
                it.fd.sync()
            }
            pending.renameTo(metadata)
        } catch (_: IOException) {
            // The download can complete without a checkpoint.
        } finally {
            pending.delete()
        }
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
