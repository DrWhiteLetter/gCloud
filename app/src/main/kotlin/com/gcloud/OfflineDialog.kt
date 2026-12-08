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
                error = failure.localizedDetail(context)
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
                        current == null -> Text(stringResource(R.string.loading))
                        current.message != null -> Text(current.message, color = MaterialTheme.colorScheme.error)
                        current.entries.isEmpty() -> Text(stringResource(R.string.offline_empty))
                        else -> Text(stringResource(R.string.offline_usage, Formatter.formatFileSize(context, current.used)))
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                items(shelf?.entries.orEmpty(), key = OfflineEntry::itemId) { entry ->
                    Column {
                        Text(entry.name, style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(entry.status.label))
                        entry.detail?.let { context.readStoredText(it, "") }?.takeIf(String::isNotEmpty)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        entry.diagnostic?.let {
                            val diagnosis = context.readStoredText(it, "")
                            if (diagnosis.isNotEmpty()) CopyDiagnosis(diagnosis)
                        }
                        if (entry.copy != null) {
                            TextButton(onClick = {
                                action {
                                    val file = withContext(Dispatchers.IO) { offline.open(entry.itemId) }
                                    error = sendFile(file, false)
                                }
                            }) { Text(stringResource(R.string.offline_open)) }
                        }
                        val retryLabel = when (entry.status) {
                            OfflineStatus.Changed -> stringResource(R.string.save_new_revision)
                            OfflineStatus.CheckFailed, OfflineStatus.Missing -> stringResource(R.string.check_version_again)
                            OfflineStatus.Failed, OfflineStatus.Canceled -> stringResource(R.string.try_again)
                            else -> null
                        }
                        if (entry.status == OfflineStatus.AwaitingLogin && onSignIn != null) {
                            TextButton(onClick = onSignIn) { Text(stringResource(R.string.sign_in_again)) }
                        }
                        if (entry.request != null) {
                            TextButton(onClick = { action { withContext(Dispatchers.IO) { offline.cancel(entry.itemId) } } }) {
                                Text(stringResource(R.string.cancel_job))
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
                        TextButton(onClick = { removing = entry }) { Text(stringResource(R.string.remove_offline)) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.close_action)) } },
        dismissButton = {
            if (shelf?.entries?.any { it.copy != null && it.request == null } == true) {
                TextButton(onClick = { action { withContext(Dispatchers.IO) { offline.checkAll() } } }) {
                    Text(stringResource(R.string.check_versions))
                }
            }
        },
    )
    removing?.let { entry ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.remove_offline_question)) },
            text = { Text(stringResource(R.string.remove_offline_file, entry.name)) },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    action { withContext(Dispatchers.IO) { offline.remove(entry.itemId) } }
                }) { Text(stringResource(R.string.remove_action)) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel_action)) } },
        )
    }
}
