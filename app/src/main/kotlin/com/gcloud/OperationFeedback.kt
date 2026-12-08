package com.gcloud

import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ReauthenticationRequired
import com.gcloud.icloud.ServiceUnavailable
import com.gcloud.icloud.UnconfirmedChange
import com.gcloud.icloud.WebAccessRequired
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import java.time.Instant

internal data class OperationFeedback(val message: String, val diagnostic: String)

internal fun Exception.feedback(operation: String, phase: String = operation): OperationFeedback {
    val cause = (this as? UnconfirmedChange)?.cause ?: this
    val http = when (cause) {
        is ServiceUnavailable -> 503
        is ProtocolFailure -> cause.httpStatus
        else -> null
    }
    val failedPhase = (cause as? ServiceUnavailable)?.phase ?: phase
    val description = when (this) {
        is UnconfirmedChange -> "iCloud hat das Ergebnis nicht bestätigt. Prüfe den Status vor einem neuen Versuch."
        is ReauthenticationRequired, is UnreadableSessionException -> "Melde dich erneut an."
        is WebAccessRequired -> "Prüfe den iCloud-Webzugriff oder bestätige den Zugriff auf einem vertrauenswürdigen Apple-Gerät."
        is DriveConflict -> message ?: "Der Eintrag hat sich geändert. Aktualisiere den Ordner."
        is DownloadSpaceException, is OfflineSpaceException -> "Der freie Gerätespeicher oder das lokale Speicherlimit reicht nicht aus."
        is ServiceUnavailable -> "Der Apple-Dienst ist vorübergehend nicht verfügbar (HTTP 503). Versuche es später erneut."
        is ProtocolFailure -> {
            val prefix = http?.let { "Apple-Dienst HTTP $it" }
            val detail = message?.trim().orEmpty()
            when {
                prefix == null -> detail.ifEmpty { "Der Apple-Dienst konnte die Anfrage nicht abschließen." }
                detail.isEmpty() -> "$prefix."
                detail.startsWith(prefix) -> detail
                else -> "$prefix. $detail"
            }
        }
        is UnknownHostException, is SocketException, is InterruptedIOException ->
            "Die Verbindung wurde unterbrochen oder antwortet nicht. Prüfe deine Internetverbindung."
        is SecurityException -> "Der Zugriff auf die Datei fehlt. Wähle die Datei erneut aus."
        is IOException -> "Der Ein-/Ausgabevorgang konnte nicht abgeschlossen werden."
        else -> "Der Vorgang konnte nicht abgeschlossen werden."
    }
    val diagnosis = buildString {
        appendLine("Vorgang: $operation")
        appendLine("Phase: $failedPhase")
        http?.let { appendLine("HTTP: $it") }
        appendLine("App-Version: ${BuildConfig.VERSION_NAME}")
        append("Zeitpunkt: ${Instant.now()}")
    }
    return OperationFeedback("$failedPhase · $description", diagnosis)
}

@Composable
internal fun CopyDiagnosis(diagnostic: String) {
    val context = LocalContext.current
    TextButton(onClick = {
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("gCloud-Diagnose", diagnostic))
    }) { Text(stringResource(R.string.copy_diagnosis)) }
}
