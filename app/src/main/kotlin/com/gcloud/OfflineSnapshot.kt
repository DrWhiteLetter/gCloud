package com.gcloud

import com.gcloud.icloud.ByteRange
import com.gcloud.icloud.DriveGateway
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.FailureReason
import com.gcloud.icloud.ProtocolFailure
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val OFFLINE_BUDGET = 1024L * 1024 * 1024
internal const val OFFLINE_RESERVE = 64L * 1024 * 1024

internal fun DriveItem.canPinOffline(): Boolean = !isFolder && !revision.isNullOrBlank() && size >= 0

internal fun offlineFits(size: Long, used: Long, free: Long): Boolean =
    size >= 0 && size <= OFFLINE_BUDGET - used && free >= OFFLINE_RESERVE && size <= free - OFFLINE_RESERVE

internal class OfflineRevisionChanged(val latest: DriveItem?) : IOException()

internal data class OfflineLocation(val parentId: String?, val path: String? = null)

internal suspend fun DriveGateway.resolveOfflineItem(itemId: String, location: OfflineLocation): DriveItem? {
    val rejected = mutableListOf<Pair<String, Int>>()
    suspend fun lookup(label: String, fetch: suspend () -> DriveItem?): DriveItem? = try {
        fetch()?.takeIf { it.id == itemId }
    } catch (failure: ProtocolFailure) {
        val status = failure.httpStatus
        if (status != 400 && status != 404) throw failure
        rejected += label to status
        null
    }
    location.parentId?.let { parent ->
        lookup("Ordnerabfrage") { listFolder(parent).firstOrNull { it.id == itemId } }?.let { return it }
    }
    location.path?.let { path ->
        lookup("Pfadabfrage") { findItemAtPath(path) }?.let { return it }
    }
    val item = lookup("Einzelabfrage") { findItem(itemId) }
    if (item == null && rejected.any { it.second == 400 }) {
        val detail = rejected.joinToString(", ") { (label, status) -> "$label HTTP $status" }
        val action = if (location.path == null) " Öffne den ursprünglichen Ordner und wähle für die Datei erneut „Offline speichern“." else ""
        throw ProtocolFailure("$detail.$action", httpStatus = 400,
            reason = if (location.path == null) FailureReason.VersionLocationUnknown else FailureReason.VersionLookupRejected)
    }
    return item
}

/** The caller publishes this private staging file only after the revision and size checks. */
internal suspend fun writeOfflineSnapshot(
    drive: DriveGateway,
    item: DriveItem,
    stage: File,
    location: OfflineLocation = OfflineLocation(null),
) {
    require(item.canPinOffline())
    val job = currentCoroutineContext()
    FileOutputStream(stage).use { backing ->
        var bytes = 0L
        val output = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                job.ensureActive()
                if (length > item.size - bytes) throw ProtocolFailure("Die Datei ist größer als von iCloud angekündigt.")
                backing.write(buffer, offset, length)
                bytes += length
            }
        }
        if (drive.supportsRevisionRanges && item.size > 0) {
            drive.downloadRevision(item, output, ByteRange(0, item.size - 1)) {}
        } else {
            // The iCloud release uses a complete transfer, without unverified resume or range semantics.
            drive.download(item.id, output)
        }
        if (bytes != item.size) throw ProtocolFailure("Der iCloud-Download ist unvollständig.")
        backing.fd.sync()
    }
    val latest = drive.resolveOfflineItem(item.id, location)
    if (latest == null || latest.revision != item.revision || latest.size != item.size || latest.isFolder) {
        throw OfflineRevisionChanged(latest)
    }
    job.ensureActive()
}
