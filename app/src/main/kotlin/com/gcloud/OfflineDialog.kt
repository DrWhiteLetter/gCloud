package com.gcloud

import androidx.compose.ui.res.stringResource
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun OfflineDialog(
    sendFile: (LocalDownload, Boolean) -> String?,
    onSignIn: (() -> Unit)?,
    locationHint: (String) -> OfflineLocation?,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val offline = (context.applicationContext as GCloudApplication).offline
    val scope = rememberCoroutineScope()
    val revision by offline.updates.collectAsState()
    var shelf by remember { mutableStateOf<OfflineShelf?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<OfflineEntry?>(null) }

    fun action(block: suspend () -> Unit) {
        scope.launch {
            error = null
            try {
                block()
            } catch (failure: IOException) {
                error = failure.message ?: "Die Aktion ist gerade nicht verfügbar."
            }
        }
    }

    LaunchedEffect(revision) { shelf = withContext(Dispatchers.IO) { offline.shelf() } }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.offline_files)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    val current = shelf
                    when {
                        current == null -> Text("Laden …")
                        current.message != null -> Text(current.message, color = MaterialTheme.colorScheme.error)
                        current.entries.isEmpty() -> Text("Wähle im Dateimenü „Offline speichern“, um eine Datei hier abzulegen.")
                        else -> Text("${Formatter.formatFileSize(context, current.used)} von 1 GiB belegt")
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                items(shelf?.entries.orEmpty(), key = OfflineEntry::itemId) { entry ->
                    Column {
                        Text(entry.name, style = MaterialTheme.typography.titleSmall)
                        Text(entry.status.label)
                        entry.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        entry.diagnostic?.let { CopyDiagnosis(it) }
                        if (entry.copy != null) {
                            TextButton(onClick = {
                                action {
                                    val file = withContext(Dispatchers.IO) { offline.open(entry.itemId) }
                                    error = sendFile(file, false)
                                }
                            }) { Text("Offline-Kopie öffnen") }
                        }
                        val retryLabel = when (entry.status) {
                            OfflineStatus.Changed -> "Neue Version speichern"
                            OfflineStatus.CheckFailed, OfflineStatus.Missing -> "Version erneut prüfen"
                            OfflineStatus.Failed, OfflineStatus.Canceled -> "Erneut versuchen"
                            else -> null
                        }
                        if (entry.status == OfflineStatus.AwaitingLogin && onSignIn != null) {
                            TextButton(onClick = onSignIn) { Text(stringResource(R.string.sign_in_again)) }
                        }
                        if (entry.request != null) {
                            TextButton(onClick = { action { withContext(Dispatchers.IO) { offline.cancel(entry.itemId) } } }) {
                                Text("Auftrag abbrechen")
                            }
                        }
                        if (retryLabel != null) {
                            val location = locationHint(entry.itemId)
                            TextButton(onClick = {
                                action { withContext(Dispatchers.IO) {
                                    offline.retry(entry.itemId, entry.targetRevision, location)
                                } }
                            }) { Text(retryLabel) }
                        }
                        TextButton(onClick = { removing = entry }) { Text("Offline-Eintrag entfernen") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.close_action)) } },
        dismissButton = {
            if (shelf?.entries?.any { it.copy != null && it.request == null } == true) {
                TextButton(onClick = { action { withContext(Dispatchers.IO) { offline.checkAll() } } }) {
                    Text("Versionen prüfen")
                }
            }
        },
    )
    removing?.let { entry ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Offline-Eintrag entfernen?") },
            text = { Text("„${entry.name}“ wird aus den Offline-Dateien entfernt.") },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    action { withContext(Dispatchers.IO) { offline.remove(entry.itemId) } }
                }) { Text("Entfernen") }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel_action)) } },
        )
    }
}
