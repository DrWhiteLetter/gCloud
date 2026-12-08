package com.gcloud

import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import com.gcloud.icloud.DriveItem
import com.gcloud.saf.PendingWrite
import com.gcloud.saf.WriteState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SaveQueueDialog(onCopy: (List<Folder>, DriveItem) -> Unit, close: () -> Unit) {
    val app = LocalContext.current.applicationContext as GCloudApplication
    val queue = app.safWrites
    val scope = rememberCoroutineScope()
    var discard by remember { mutableStateOf<PendingWrite?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    val runAction: (suspend () -> Unit) -> Unit = { action ->
        scope.launch {
            actionError = null
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                actionError = "Die Aktion ist gerade nicht verfügbar. Prüfe deine iCloud-Anmeldung."
            }
        }
    }
    val revision by queue.updates.collectAsState()
    var entries by remember(queue) { mutableStateOf<List<PendingWrite>?>(null) }
    var destinations by remember(queue) { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(queue, revision) {
        val current = withContext(Dispatchers.IO) { queue.visible() }
        entries = current
        destinations = if (current.isEmpty()) emptyMap() else withContext(Dispatchers.IO) {
            try {
                queue.savedCopies(current)
            } catch (_: java.io.IOException) {
                emptyMap()
            }
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Dateien aus anderen Apps") },
        text = {
            val current = entries
            if (current.isNullOrEmpty()) Text(if (current == null) "Laden …" else "Keine Speicheraufträge.")
            else LazyColumn(Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                actionError?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
                items(current, key = PendingWrite::id) { entry ->
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Text(entry.name, style = MaterialTheme.typography.titleSmall)
                        Text(if (entry.original != null && entry.state == WriteState.Ready)
                            "Kopie lokal gesichert · wartet auf Upload" else entry.state.label)
                        if (entry.original != null && entry.state == WriteState.Done) {
                            Text(destinations[entry.parent] ?: "Bearbeitete Kopie in iCloud",
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                scope.launch {
                                    actionError = null
                                    try {
                                        val (path, item) = withContext(Dispatchers.IO) { queue.savedCopy(entry.id) }
                                        close()
                                        onCopy(path, item)
                                    } catch (failure: java.io.FileNotFoundException) {
                                        actionError = failure.message
                                    } catch (failure: java.io.IOException) {
                                        actionError = failure.feedback("Kopie anzeigen").message
                                    }
                                }
                            }) { Text(stringResource(R.string.show_copy)) }
                        }
                        entry.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Row {
                            if (entry.state in setOf(WriteState.Failed, WriteState.Uncertain) ||
                                entry.state == WriteState.Ready && entry.detail != null
                            ) {
                                TextButton(onClick = { runAction { queue.retry(entry.id) } }) {
                                    Text(if (entry.state == WriteState.Uncertain) "Abgleichen" else "Erneut versuchen")
                                }
                            }
                            if (entry.state in setOf(WriteState.Interrupted, WriteState.Failed, WriteState.Uncertain)) {
                                TextButton(onClick = { discard = entry }) { Text("Verwerfen") }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.close_action)) } },
    )
    discard?.let { entry ->
        AlertDialog(
            onDismissRequest = { discard = null },
            title = { Text("Lokale Arbeitskopie verwerfen?") },
            text = {
                Column {
                    Text(entry.name)
                    if (entry.state == WriteState.Uncertain) {
                        Text("Die Änderung in iCloud bleibt unbestätigt. Diese Aktion entfernt nur deine lokale Kopie.")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    discard = null
                    runAction { queue.discard(entry.id) }
                }) { Text("Verwerfen") }
            },
            dismissButton = { TextButton(onClick = { discard = null }) { Text(stringResource(R.string.cancel_action)) } },
        )
    }
}
