package com.gcloud

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.DriveGateway
import com.gcloud.icloud.DriveItem
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Locale

internal enum class PreviewKind(val limit: Int) { Text(256 * 1024), Image(8 * 1024 * 1024) }

internal sealed interface FilePreview {
    data class Text(val content: String) : FilePreview
    data class Image(val content: Bitmap) : FilePreview
}

internal fun previewKind(item: DriveItem): PreviewKind? {
    if (item.isFolder) return null
    val kind = when (item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "txt", "md", "csv", "tsv", "json", "log" -> PreviewKind.Text
        "jpg", "jpeg", "png", "webp" -> PreviewKind.Image
        else -> return null
    }
    return kind.takeIf { item.size in 0L..it.limit.toLong() }
}

internal suspend fun loadPreview(drive: DriveGateway, item: DriveItem): FilePreview {
    val kind = requireNotNull(previewKind(item))
    val bytes = ByteArrayOutputStream()
    val bounded = object : OutputStream() {
        override fun write(value: Int) {
            if (bytes.size() >= kind.limit) tooLarge()
            bytes.write(value)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            if (length > kind.limit - bytes.size()) tooLarge()
            bytes.write(buffer, offset, length)
        }
    }
    drive.download(item.id, bounded)
    val data = bytes.toByteArray()
    return when (kind) {
        PreviewKind.Text -> try {
            FilePreview.Text(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString())
        } catch (_: CharacterCodingException) {
            throw DriveConflict("Die Textvorschau unterstützt UTF-8. Du kannst die Datei herunterladen und öffnen.")
        }
        PreviewKind.Image -> FilePreview.Image(decodePreview(data))
    }
}

private fun tooLarge(): Nothing = throw DriveConflict("Die Datei ist für eine Vorschau zu groß.")

private fun decodePreview(data: ByteArray): Bitmap {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) throw DriveConflict("Das Bild konnte nicht geöffnet werden.")
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 2048) {
        options.inSampleSize *= 2
    }
    options.inJustDecodeBounds = false
    return BitmapFactory.decodeByteArray(data, 0, data.size, options)
        ?: throw DriveConflict("Das Bild konnte nicht geöffnet werden.")
}
