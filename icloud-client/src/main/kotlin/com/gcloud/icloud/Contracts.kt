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
        throw DriveConflict(FailureReason.ResumeUnsupported)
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
        throw DriveConflict(FailureReason.RestoreUnsupported)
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

class ReauthenticationRequired : IOException("iCloud session expired")
class WebAccessRequired : IOException("iCloud web access or ADP approval required")
enum class FailureReason {
    SignInRejected, AccountConfirmation, InvalidCode, InvalidName, InvalidNameCharacters, NameTooLong,
    NameTaken, InvalidDestination, DestinationMissing, ChangedItem, ReadOnlyFolder, ChangeRejected,
    ChangedRevision, VersionLookupRejected, VersionLocationUnknown, ResumeUnsupported, RestoreUnsupported,
    DemoUploadLimit, TrashItemMissing,
}

class ProtocolFailure(
    message: String, val httpStatus: Int? = null, val reason: FailureReason? = null,
) : IOException(message) {
    constructor(reason: FailureReason, httpStatus: Int? = null) : this(reason.name, httpStatus, reason)
}

class DriveConflict(message: String, val reason: FailureReason? = null) : IOException(message) {
    constructor(reason: FailureReason) : this(reason.name, reason)
}

enum class ServicePhase {
    Verification, Trust, SignIn, Setup, Restore, CreateFolder, Drive,
}

class ServiceUnavailable(val stage: ServicePhase) :
    IOException("Apple service unavailable (HTTP 503, ${stage.name})")
class UnconfirmedChange(cause: IOException? = null) :
    IOException("iCloud did not confirm the change", cause)

fun driveNameProblem(name: String): FailureReason? = when {
    name.isBlank() || name != name.trim() || name == "." || name == ".." -> FailureReason.InvalidName
    name.any { it == '/' || it == '\\' || it.isISOControl() } -> FailureReason.InvalidNameCharacters
    name.toByteArray(Charsets.UTF_8).size > 255 -> FailureReason.NameTooLong
    else -> null
}

internal fun requireDriveName(name: String) {
    driveNameProblem(name)?.let { throw DriveConflict(it) }
}

internal fun List<DriveItem>.requireAvailableName(name: String, exceptId: String? = null) {
    val key = name.comparisonName()
    if (any { it.id != exceptId && it.name.comparisonName() == key }) {
        throw DriveConflict(FailureReason.NameTaken)
    }
}

internal fun String.comparisonName(): String = Normalizer.normalize(this, Normalizer.Form.NFC).lowercase(Locale.ROOT)
