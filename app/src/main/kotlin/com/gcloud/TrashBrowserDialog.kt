package com.gcloud

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.gcloud.icloud.DriveItem
import java.io.IOException

@Composable
internal fun TrashBrowserDialog(model: DriveViewModel, close: () -> Unit) {
    val context = LocalContext.current
    var entries by remember { mutableStateOf<List<DriveItem>?>(null) }
    var failure by remember { mutableStateOf<OperationFeedback?>(null) }
    var selected by remember { mutableStateOf<DriveItem?>(null) }
    LaunchedEffect(model) {
        try {
            entries = model.trashEntries()
        } catch (error: IOException) {
            failure = error.feedback(context, context.getString(R.string.trash_read_operation))
        }
    }
    AlertDialog(
        title = { Text(stringResource(R.string.trash_title)) },
        onDismissRequest = close,
        text = {
            val current = entries
            val error = failure
            when {
                error != null -> Column {
                    Text(error.message)
                    CopyDiagnosis(error.diagnostic)
                }
                current == null -> CircularProgressIndicator()
                current.isEmpty() -> Text(stringResource(R.string.trash_empty))
                else -> LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(current.distinctBy(DriveItem::id), key = DriveItem::id) { item ->
                        Column {
                            Text(item.name)
                            TextButton(enabled = item.manageable && item.revision != null, onClick = { selected = item }) {
                                Text(stringResource(R.string.restore_item))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.close_action)) } },
    )
    selected?.let { item ->
        AlertDialog(
            title = { Text(stringResource(R.string.restore_item)) },
            text = { Text(stringResource(R.string.restore_item_question, item.name)) },
            onDismissRequest = { selected = null },
            confirmButton = {
                TextButton(onClick = {
                    selected = null
                    close()
                    model.restoreTrashEntry(item)
                }) { Text(stringResource(R.string.restore_item)) }
            },
            dismissButton = { TextButton(onClick = { selected = null }) { Text(stringResource(R.string.cancel_action)) } },
        )
    }
}
