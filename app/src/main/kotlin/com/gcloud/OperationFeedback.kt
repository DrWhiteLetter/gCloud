package com.gcloud

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.FailureReason
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ReauthenticationRequired
import com.gcloud.icloud.ServicePhase
import com.gcloud.icloud.ServiceUnavailable
import com.gcloud.icloud.UnconfirmedChange
import com.gcloud.icloud.WebAccessRequired
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import java.time.Instant

internal data class OperationFeedback(val message: String, val diagnostic: String)

internal data class FailurePresentation(
    @StringRes val detail: Int,
    val http: Int? = null,
    @StringRes val phase: Int? = null,
)

internal class UserFacingIOException(@StringRes val detail: Int) : IOException()
internal class UserFacingFileNotFound(@StringRes val detail: Int) : FileNotFoundException()

@get:StringRes
internal val FailureReason.resource: Int get() = when (this) {
    FailureReason.SignInRejected -> R.string.error_credentials
    FailureReason.AccountConfirmation -> R.string.error_account_confirmation
    FailureReason.InvalidCode -> R.string.error_invalid_code
    FailureReason.InvalidName -> R.string.error_invalid_name
    FailureReason.InvalidNameCharacters -> R.string.error_name_characters
    FailureReason.NameTooLong -> R.string.error_name_length
    FailureReason.NameTaken -> R.string.error_name_taken
    FailureReason.InvalidDestination -> R.string.error_invalid_destination
    FailureReason.DestinationMissing -> R.string.error_destination_missing
    FailureReason.ChangedItem -> R.string.error_item_changed
    FailureReason.ReadOnlyFolder -> R.string.error_read_only
    FailureReason.ChangeRejected -> R.string.error_change_rejected
    FailureReason.ChangedRevision -> R.string.error_revision_changed
    FailureReason.VersionLookupRejected -> R.string.error_version_lookup
    FailureReason.VersionLocationUnknown -> R.string.error_version_location
    FailureReason.ResumeUnsupported -> R.string.error_resume_unsupported
    FailureReason.RestoreUnsupported -> R.string.error_restore_unsupported
    FailureReason.DemoUploadLimit -> R.string.error_demo_upload_limit
    FailureReason.TrashItemMissing -> R.string.error_trash_item_missing
}

internal fun Exception.failurePresentation(): FailurePresentation {
    val cause = (this as? UnconfirmedChange)?.cause ?: this
    val phase = when ((cause as? ServiceUnavailable)?.stage) {
        ServicePhase.Verification -> R.string.check_verification
        ServicePhase.Trust -> R.string.two_factor
        ServicePhase.SignIn -> R.string.finish_sign_in
        ServicePhase.Setup -> R.string.prepare_sign_in
        ServicePhase.Restore -> R.string.restore_session
        ServicePhase.CreateFolder -> R.string.create_folder_operation
        ServicePhase.Drive -> R.string.icloud_drive
        null -> null
    }
    val http = when (cause) {
        is ServiceUnavailable -> 503
        is ProtocolFailure -> cause.httpStatus
        else -> null
    }
    val detail = when (this) {
        is UnconfirmedChange -> R.string.error_unconfirmed
        is ReauthenticationRequired, is UnreadableSessionException -> R.string.please_sign_in
        is WebAccessRequired -> R.string.error_web_access
        is DriveConflict -> reason?.resource ?: R.string.error_item_changed
        is DownloadSpaceException, is OfflineSpaceException, is com.gcloud.saf.NoStageSpace -> R.string.error_space
        is ServiceUnavailable -> R.string.error_service_unavailable
        is ProtocolFailure -> reason?.resource ?: R.string.error_protocol
        is UnknownHostException, is SocketException, is InterruptedIOException -> R.string.error_network
        is SecurityException -> R.string.error_permission
        is UserFacingIOException -> this.detail
        is UserFacingFileNotFound -> this.detail
        is FileNotFoundException -> R.string.error_file_unavailable
        is IOException -> R.string.error_io
        else -> R.string.operation_failed
    }
    return FailurePresentation(detail, http, phase)
}

internal fun Exception.localizedDetail(context: Context): String {
    val info = failurePresentation()
    val detail = context.getString(info.detail)
    return info.http?.let { context.getString(R.string.error_http, it, detail) } ?: detail
}

internal fun Exception.feedback(context: Context, operation: String, phase: String = operation): OperationFeedback {
    val info = failurePresentation()
    val failedPhase = info.phase?.let(context::getString) ?: phase
    val diagnosis = buildString {
        appendLine(context.getString(R.string.diagnosis_operation, operation))
        appendLine(context.getString(R.string.diagnosis_phase, failedPhase))
        info.http?.let { appendLine(context.getString(R.string.diagnosis_http, it)) }
        appendLine(context.getString(R.string.diagnosis_version, BuildConfig.VERSION_NAME))
        append(context.getString(R.string.diagnosis_time, Instant.now().toString()))
    }
    return OperationFeedback(context.getString(R.string.phase_message, failedPhase, localizedDetail(context)), diagnosis)
}

@Composable
internal fun CopyDiagnosis(diagnostic: String) {
    val context = LocalContext.current
    val label = stringResource(R.string.diagnosis_label)
    TextButton(onClick = {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, diagnostic))
    }) { Text(stringResource(R.string.copy_diagnosis)) }
}
