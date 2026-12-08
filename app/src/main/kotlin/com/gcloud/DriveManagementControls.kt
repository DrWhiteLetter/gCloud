package com.gcloud

import androidx.compose.ui.res.stringResource
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.driveNameProblem

internal data class NameRequest(val item: DriveItem? = null)
internal fun Modifier.driveEntryKeys(
    onSelect: ((Boolean) -> Unit)?,
    onSelectAll: (() -> Unit)?,
    onRename: (() -> Unit)?,
    onTrash: (() -> Unit)?,
    onContext: (() -> Unit)?,
): Modifier = onPreviewKeyEvent { event ->
    val key = event.nativeKeyEvent
    if (key.action != KeyEvent.ACTION_DOWN || key.repeatCount != 0) return@onPreviewKeyEvent false
    val action = when {
        key.keyCode == KeyEvent.KEYCODE_SPACE && (key.isCtrlPressed || key.isShiftPressed) ->
            onSelect?.let { select -> { select(key.isShiftPressed) } }
        key.keyCode == KeyEvent.KEYCODE_A && key.isCtrlPressed -> onSelectAll
        key.keyCode == KeyEvent.KEYCODE_F2 -> onRename
        key.keyCode == KeyEvent.KEYCODE_FORWARD_DEL -> onTrash
        key.keyCode == KeyEvent.KEYCODE_MENU || key.keyCode == KeyEvent.KEYCODE_F10 && key.isShiftPressed -> onContext
        else -> null
    }
    action?.invoke()
    action != null
}

@Composable
internal fun DriveActionMenu(
    description: String,
    enabled: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier) {
        IconButton(onClick = { onExpandedChange(true) }, enabled = enabled) {
            Icon(Icons.Default.MoreVert, description)
        }
        DropdownMenu(expanded = enabled && expanded, onDismissRequest = { onExpandedChange(false) }, content = content)
    }
}

@Composable
internal fun EntryMenuItems(
    item: DriveItem,
    state: DriveState,
    model: DriveViewModel,
    onRename: () -> Unit,
    onTrash: () -> Unit,
    closeMenu: () -> Unit,
) {
    if (item.isFolder) {
        DropdownMenuItem(text = { Text(stringResource(R.string.open_file)) }, onClick = {
            closeMenu()
            model.clearSelection()
            model.pick(item)
        })
    } else {
        if (previewKind(item) != null) {
            DropdownMenuItem(text = { Text(stringResource(R.string.preview_file)) }, onClick = { closeMenu(); model.preview(item) })
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.download_file)) },
            enabled = state.transfer?.active != true,
            onClick = { closeMenu(); model.startDownload(item) },
        )
        if (item.canPinOffline()) {
            DropdownMenuItem(text = { Text(stringResource(R.string.save_offline)) }, onClick = { closeMenu(); model.pinOffline(item) })
        }
    }
    if (item.manageable && state.canManage) {
        DropdownMenuItem(text = { Text(stringResource(R.string.rename_action)) }, onClick = { closeMenu(); onRename() })
        DropdownMenuItem(
            text = { Text(stringResource(R.string.move_entry)) },
            onClick = { closeMenu(); model.beginMove(listOf(item)) },
        )
        DropdownMenuItem(text = { Text(stringResource(R.string.trash_entry)) }, onClick = { closeMenu(); onTrash() })
        val selected = item.id in state.selection
        DropdownMenuItem(
            text = { Text(if (selected) stringResource(R.string.unselect_entry) else stringResource(R.string.choose_entry)) },
            onClick = { closeMenu(); model.toggleSelection(item) },
        )
    }
}

@Composable
internal fun NameDialog(request: NameRequest, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember(request) { mutableStateOf(request.item?.name.orEmpty()) }
    val error = driveNameProblem(name)?.let { stringResource(it.resource) }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(if (request.item == null) stringResource(R.string.new_folder) else stringResource(R.string.rename_action)) },
        text = {
            OutlinedTextField(
                name, { name = it }, label = { Text(stringResource(R.string.name_label)) }, singleLine = true,
                isError = name.isNotEmpty() && error != null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (error == null) onConfirm(name) }),
                supportingText = { if (name.isNotEmpty() && error != null) Text(error) },
            )
        },
        confirmButton = {
            Button(onClick = { onConfirm(name) }, enabled = error == null) {
                Text(if (request.item == null) stringResource(R.string.create_action) else stringResource(R.string.save_action))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel_action)) } },
    )
}

@Composable
internal fun TrashDialog(items: List<DriveItem>, onDismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.trash_question)) },
        text = {
            Text(
                if (items.size == 1) stringResource(R.string.trash_one, items.first().name)
                else stringResource(R.string.trash_many, items.size),
            )
        },
        confirmButton = { Button(onClick = confirm) { Text(stringResource(R.string.trash_entry)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel_action)) } },
    )
}

@Composable
internal fun UploadPanel(state: UploadState, cancel: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${state.phase} · ${state.name}", Modifier.weight(1f), maxLines = 2)
            TextButton(onClick = cancel) { Text(stringResource(R.string.cancel_action)) }
        }
        val total = state.progress.total?.takeIf { it > 0 }
        if (total == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else LinearProgressIndicator(
            progress = { (state.progress.bytes.toDouble() / total).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun OperationPanel(operation: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(operation, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
internal fun PreviewDialog(state: PreviewState, close: () -> Unit, download: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(state.item.name, maxLines = 2) },
        text = {
            when (val file = state.file) {
                is FilePreview.Text -> SelectionContainer {
                    Text(file.content, Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()))
                }
                is FilePreview.Image -> Image(
                    file.content.asImageBitmap(), state.item.name, Modifier.fillMaxWidth().heightIn(max = 400.dp),
                )
                null -> state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    ?: CircularProgressIndicator()
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.close_action)) } },
        dismissButton = { TextButton(onClick = download) { Text(stringResource(R.string.download_file)) } },
    )
}

@Composable
internal fun ChangeDialog(
    report: ChangeReport, close: () -> Unit, onImport: (() -> Unit)? = null, onCheck: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(report.summary) },
        text = {
            Column(
                Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                report.confirmed.forEach { Text(stringResource(R.string.confirmed_item, it)) }
                report.failures.forEach { Text(it) }
                report.pending.forEach { Text(stringResource(R.string.uncertain_item, it.name)) }
                report.diagnostic?.let { CopyDiagnosis(it) }
            }
        },
        confirmButton = {
            when {
                onCheck != null -> TextButton(onClick = onCheck) { Text(stringResource(R.string.check_status)) }
                onImport != null -> TextButton(onClick = onImport) { Text(stringResource(R.string.select_file)) }
                else -> TextButton(onClick = close) { Text(if (report.requiresLogin) stringResource(R.string.sign_in_again) else stringResource(R.string.close_action)) }
            }
        },
        dismissButton = { if (onCheck != null || onImport != null) TextButton(onClick = close) { Text(stringResource(R.string.close_action)) } },
    )
}
