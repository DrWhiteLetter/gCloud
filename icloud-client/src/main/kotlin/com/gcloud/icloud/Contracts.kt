package com.gcloud.icloud

import java.io.IOException
import java.io.File
import java.io.OutputStream
import java.text.Normalizer
import java.time.Instant
import java.util.Locale

interface AccountSession {
    fun cachedAccountId(): String? = null
    fun offlineAccountId(): String? = cachedAccountId()
    suspend fun login(username: String, password: CharArray): TwoFactorChallenge?
    suspend fun requestCode(phoneNumberId: String? = null)
    suspend fun verifyCode(code: CharArray): SessionState
    suspend fun requestDriveAccess(): SessionState = restore()
    suspend fun restore(): SessionState
    suspend fun logout()
}

interface DriveGateway {
    val supportsRevisionRanges: Boolean get() = false
    suspend fun listRoot(): List<DriveItem> = listFolder(ROOT_ID)
    suspend fun listFolder(folderId: String): List<DriveItem>
    suspend fun findItem(itemId: String): DriveItem?
    suspend fun findItemAtPath(path: String): DriveItem? = null
    suspend fun download(
        itemId: String,
        destination: OutputStream,
        range: ByteRange? = null,
        progress: (TransferProgress) -> Unit = {},
    )
    suspend fun downloadRevision(
        item: DriveItem, destination: OutputStream, range: ByteRange, progress: (TransferProgress) -> Unit,
    ) {
        throw DriveConflict("Dieser Dienst unterstützt keine bestätigte Transferfortsetzung.")
    }
    suspend fun downloadResumable(
        item: DriveItem,
        parentId: String?,
        destination: OutputStream,
        resume: DownloadResume?,
        onValidator: (String) -> Unit,
        progress: (TransferProgress) -> Unit,
    ) {
        val revision = item.revision
        if (!supportsRevisionRanges || revision == null || item.size <= 0) {
            if (resume != null) throw DownloadResumeRejected()
            download(item.id, destination, progress = progress)
            return
        }
        if (resume != null && resume.validator != revision) throw DownloadResumeRejected()
        onValidator(revision)
        downloadRevision(item, destination, ByteRange(resume?.offset ?: 0, item.size - 1), progress)
    }
    suspend fun createFolder(parentId: String, name: String): FolderCreation
    suspend fun uploadNew(
        parentId: String, name: String, source: File, type: String?,
        beforeCommit: (String) -> Unit = {}, progress: (TransferProgress) -> Unit,
    ): String
    suspend fun rename(parentId: String, item: DriveItem, name: String)
    suspend fun move(parentId: String, item: DriveItem, targetPath: List<String>)
    suspend fun trash(parentId: String, item: DriveItem)
    suspend fun listTrash(): List<DriveItem> = emptyList()
    suspend fun restoreFromTrash(item: DriveItem) {
        throw DriveConflict("Dieser Dienst unterstützt die Wiederherstellung nicht.")
    }
    suspend fun isInTrash(itemId: String): Boolean = listTrash().any { it.id == itemId }
}

// Prefer the folder listing for known locations. The iCloud single-item response is less consistent.
suspend fun DriveGateway.findItemInParent(itemId: String, parentId: String?): DriveItem? {
    val child = try {
        parentId?.let { listFolder(it).firstOrNull { child -> child.id == itemId } }
    } catch (_: ProtocolFailure) {
        null
    }
    return child ?: findItem(itemId)
}

const val ROOT_ID = "FOLDER::com.apple.CloudDocs::root"

data class ByteRange(val start: Long, val endInclusive: Long) {
    init {
        require(start >= 0 && endInclusive >= start && endInclusive < Long.MAX_VALUE)
    }
    val length: Long get() = endInclusive - start + 1
}

data class TransferProgress(val bytes: Long, val total: Long?)
data class DownloadResume(val offset: Long, val validator: String)
class DownloadResumeRejected : IOException("Der Download muss neu gestartet werden.")
enum class FolderCreation { Confirmed, VisibleAfterUnconfirmedResponse }

data class TrustedPhone(val id: String, val label: String)

sealed interface TwoFactorChallenge {
    data class Device(val phones: List<TrustedPhone>) : TwoFactorChallenge
    data class Sms(val phones: List<TrustedPhone>) : TwoFactorChallenge
}

sealed interface SessionState {
    data object SignedOut : SessionState
    data object ReauthenticationRequired : SessionState
    data class Restored(val accountId: String) : SessionState
}

data class DriveItem(
    val id: String,
    val name: String,
    val size: Long,
    val isFolder: Boolean,
    val modifiedAt: Instant? = null,
    val revision: String? = null,
    val manageable: Boolean = true,
)

class ReauthenticationRequired : IOException("Die iCloud-Sitzung ist abgelaufen.")
class WebAccessRequired : IOException("iCloud-Webzugriff oder ADP-Freigabe erforderlich.")
class ProtocolFailure(message: String, val httpStatus: Int? = null) : IOException(message)
class DriveConflict(message: String) : IOException(message)
class ServiceUnavailable(val phase: String) :
    IOException("Apple-Dienst vorübergehend nicht verfügbar (HTTP 503, $phase). Warte kurz und versuche es erneut.")
class UnconfirmedChange(cause: IOException? = null) :
    IOException("iCloud hat die Änderung nicht bestätigt. Prüfe den Ordner vor einem neuen Versuch.", cause)

fun driveNameError(name: String): String? = when {
    name.isBlank() || name != name.trim() || name == "." || name == ".." -> "Gib einen gültigen Namen ein."
    name.any { it == '/' || it == '\\' || it.isISOControl() } -> "Der Name enthält unzulässige Zeichen."
    name.toByteArray(Charsets.UTF_8).size > 255 -> "Der Name ist zu lang."
    else -> null
}

internal fun requireDriveName(name: String) {
    driveNameError(name)?.let { throw DriveConflict(it) }
}

internal fun List<DriveItem>.requireAvailableName(name: String, exceptId: String? = null) {
    val key = name.comparisonName()
    if (any { it.id != exceptId && it.name.comparisonName() == key }) {
        throw DriveConflict("Der Name ist im Zielordner bereits vergeben.")
    }
}

internal fun String.comparisonName(): String = Normalizer.normalize(this, Normalizer.Form.NFC).lowercase(Locale.ROOT)
