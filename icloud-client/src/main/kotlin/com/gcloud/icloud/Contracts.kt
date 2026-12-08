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
enum class FailureReason {
    SignInRejected, AccountConfirmation, InvalidCode, InvalidName, InvalidNameCharacters, NameTooLong,
    NameTaken, InvalidDestination, DestinationMissing, ChangedItem, ReadOnlyFolder, ChangeRejected,
    ChangedRevision, VersionLookupRejected, VersionLocationUnknown,
}

class ProtocolFailure(
    message: String, val httpStatus: Int? = null, val reason: FailureReason? = null,
) : IOException(message)

class DriveConflict(message: String, val reason: FailureReason? = null) : IOException(message)

enum class ServicePhase(val diagnosticLabel: String) {
    Verification("Bestätigungscode"), Trust("Zwei-Faktor-Bestätigung"), SignIn("Anmeldung abschließen"),
    Setup("Anmeldung vorbereiten"), Restore("Sitzung wiederherstellen"), CreateFolder("Ordner anlegen"), Drive("iCloud Drive"),
}

class ServiceUnavailable(val stage: ServicePhase) :
    IOException("Apple service unavailable (HTTP 503, ${stage.name})") {
    val phase: String get() = stage.diagnosticLabel
}
class UnconfirmedChange(cause: IOException? = null) :
    IOException("iCloud hat die Änderung nicht bestätigt. Prüfe den Ordner vor einem neuen Versuch.", cause)

fun driveNameProblem(name: String): FailureReason? = when {
    name.isBlank() || name != name.trim() || name == "." || name == ".." -> FailureReason.InvalidName
    name.any { it == '/' || it == '\\' || it.isISOControl() } -> FailureReason.InvalidNameCharacters
    name.toByteArray(Charsets.UTF_8).size > 255 -> FailureReason.NameTooLong
    else -> null
}

fun driveNameError(name: String): String? = driveNameProblem(name)?.let { problem ->
    when (problem) {
        FailureReason.InvalidName -> "Gib einen gültigen Namen ein."
        FailureReason.InvalidNameCharacters -> "Der Name enthält unzulässige Zeichen."
        FailureReason.NameTooLong -> "Der Name ist zu lang."
        else -> error("Invalid name problem")
    }
}

internal fun requireDriveName(name: String) {
    driveNameProblem(name)?.let { throw DriveConflict(it.name, it) }
}

internal fun List<DriveItem>.requireAvailableName(name: String, exceptId: String? = null) {
    val key = name.comparisonName()
    if (any { it.id != exceptId && it.name.comparisonName() == key }) {
        throw DriveConflict("Der Name ist im Zielordner bereits vergeben.", FailureReason.NameTaken)
    }
}

internal fun String.comparisonName(): String = Normalizer.normalize(this, Normalizer.Form.NFC).lowercase(Locale.ROOT)
