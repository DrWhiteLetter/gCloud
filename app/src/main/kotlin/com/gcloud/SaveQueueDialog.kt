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
    val context = LocalContext.current
    val app = context.applicationContext as GCloudApplication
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
                actionError = context.getString(R.string.queue_action_unavailable)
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
        title = { Text(stringResource(R.string.save_queue)) },
        text = {
            val current = entries
            if (current.isNullOrEmpty()) Text(if (current == null) stringResource(R.string.loading) else stringResource(R.string.no_save_jobs))
            else LazyColumn(Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                actionError?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
                items(current, key = PendingWrite::id) { entry ->
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Text(entry.name, style = MaterialTheme.typography.titleSmall)
                        Text(if (entry.original != null && entry.state == WriteState.Ready)
                            stringResource(R.string.copy_local) else stringResource(entry.state.label))
                        if (entry.original != null && entry.state == WriteState.Done) {
                            Text(destinations[entry.parent] ?: stringResource(R.string.copy_in_cloud),
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                scope.launch {
                                    actionError = null
                                    try {
                                        val (path, item) = withContext(Dispatchers.IO) { queue.savedCopy(entry.id) }
                                        close()
                                        onCopy(path, item)
                                    } catch (failure: java.io.FileNotFoundException) {
                                        actionError = failure.localizedDetail(context)
                                    } catch (failure: java.io.IOException) {
                                        actionError = failure.feedback(context, context.getString(R.string.show_copy)).message
                                    }
                                }
                            }) { Text(stringResource(R.string.show_copy)) }
                        }
                        entry.detail?.let { context.readStoredText(it, "") }?.takeIf(String::isNotEmpty)?.let {
                            Text(it,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Row {
                            if (entry.state in setOf(WriteState.Failed, WriteState.Uncertain) ||
                                entry.state == WriteState.Ready && entry.detail != null
                            ) {
                                TextButton(onClick = { runAction { queue.retry(entry.id) } }) {
                                    Text(if (entry.state == WriteState.Uncertain) stringResource(R.string.reconcile) else stringResource(R.string.try_again))
                                }
                            }
                            if (entry.state in setOf(WriteState.Interrupted, WriteState.Failed, WriteState.Uncertain)) {
                                TextButton(onClick = { discard = entry }) { Text(stringResource(R.string.discard_action)) }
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
            title = { Text(stringResource(R.string.discard_stage_question)) },
            text = {
                Column {
                    Text(entry.name)
                    if (entry.state == WriteState.Uncertain) {
                        Text(stringResource(R.string.discard_only_local))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    discard = null
                    runAction { queue.discard(entry.id) }
                }) { Text(stringResource(R.string.discard_action)) }
            },
            dismissButton = { TextButton(onClick = { discard = null }) { Text(stringResource(R.string.cancel_action)) } },
        )
    }
}
