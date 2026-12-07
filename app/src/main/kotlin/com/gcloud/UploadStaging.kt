package com.gcloud

import android.content.ContentResolver
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.TransferProgress
import com.gcloud.icloud.driveNameError
import java.io.File
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class ImportSource(val uri: Uri, val name: String, val size: Long?, val type: String?)

internal class UploadStaging(private val resolver: ContentResolver, cache: File) {
    private val directory = File(cache, "upload-staging")

    fun inspect(uri: Uri): ImportSource {
        val type = resolver.getType(uri)
        if (type == DocumentsContract.Document.MIME_TYPE_DIR) {
            throw DriveConflict("Wähle eine Datei aus. Ordner können hier nicht hochgeladen werden.")
        }
        val metadata = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
        val (name, size) = metadata?.use { cursor ->
            if (!cursor.moveToFirst()) null else {
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                val displayed = if (nameColumn >= 0) cursor.getString(nameColumn) else null
                val size = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else null
                displayed to size?.takeIf { it >= 0 }
            }
        } ?: (null to null)
        val fileName = name ?: throw DriveConflict("Die ausgewählte Datei hat keinen verwendbaren Namen.")
        driveNameError(fileName)?.let { throw DriveConflict(it) }
        return ImportSource(uri, fileName, size, type)
    }

    suspend fun stage(file: ImportSource, progress: (TransferProgress) -> Unit): File {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Upload-Ablage fehlt")
        val limit = minOf(8L * 1024 * 1024 * 1024, StatFs(directory.path).availableBytes - 16L * 1024 * 1024)
        if (limit < 0 || (file.size ?: 0) > limit) throw DownloadSpaceException()
        val target = File.createTempFile("import-", ".part", directory)
        val job = currentCoroutineContext()
        try {
            val input = resolver.openInputStream(file.uri) ?: throw IOException("Datei ist nicht lesbar")
            input.use {
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var bytes = 0L
                    var reported = 0L
                    progress(TransferProgress(0, file.size))
                    while (true) {
                        job.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        bytes += read
                        if (bytes > limit) throw DownloadSpaceException()
                        output.write(buffer, 0, read)
                        if (bytes - reported >= 1024 * 1024) {
                            progress(TransferProgress(bytes, file.size))
                            reported = bytes
                        }
                    }
                    if (file.size != null && bytes != file.size) {
                        throw DriveConflict("Die Dateigröße stimmt nicht mehr. Wähle die Datei erneut aus.")
                    }
                }
            }
            return target
        } catch (failure: Exception) {
            target.delete()
            throw failure
        }
    }

    fun clear() {
        directory.listFiles().orEmpty().forEach { it.delete() }
    }
}
