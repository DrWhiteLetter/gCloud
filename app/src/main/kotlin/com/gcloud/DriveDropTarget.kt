package com.gcloud

import android.content.ContentResolver
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DriveDropTarget(
    enabled: Boolean,
    destination: Folder,
    model: DriveViewModel,
    openPicker: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val activity by rememberUpdatedState(LocalActivity.current)
    val canDrop by rememberUpdatedState(enabled)
    val folder by rememberUpdatedState(destination)
    var hovering by remember { mutableStateOf(false) }
    val dropLabel = stringResource(R.string.drop_here, destination.name)
    var rejected by remember { mutableStateOf(false) }
    val target = remember(model) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { hovering = true }
            override fun onExited(event: DragAndDropEvent) { hovering = false }
            override fun onEnded(event: DragAndDropEvent) { hovering = false }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                hovering = false
                if (!canDrop) return false
                val drag = event.toAndroidDragEvent()
                val clip = drag.clipData ?: return false
                val uris = (0 until clip.itemCount).map { clip.getItemAt(it).uri }
                if (uris.isEmpty() || uris.any { it?.scheme != ContentResolver.SCHEME_CONTENT }) {
                    rejected = true
                    return false
                }
                val permission = try {
                    activity?.requestDragAndDropPermissions(drag)
                } catch (_: SecurityException) {
                    null
                }
                if (permission == null) {
                    rejected = true
                    return false
                }
                val upload = model.importDrop(folder.id, uris.filterNotNull())
                if (upload == null) {
                    permission.release()
                    return false
                }
                upload.invokeOnCompletion { permission.release() }
                return true
            }
        }
    }

    Box(modifier.dragAndDropTarget(
        shouldStartDragAndDrop = { canDrop && it.toAndroidDragEvent().clipDescription != null },
        target = target,
    )) {
        content()
        if (hovering && enabled) {
            Box(
                Modifier.matchParentSize().border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.medium),
                contentAlignment = Alignment.Center,
            ) {
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer) {
                    Text(dropLabel, Modifier.padding(12.dp))
                }
            }
        }
    }
    if (rejected) AlertDialog(
        onDismissRequest = { rejected = false },
        title = { Text(stringResource(R.string.drop_failed)) },
        text = { Text(stringResource(R.string.drop_failed_body)) },
        confirmButton = {
            TextButton(
                enabled = enabled,
                onClick = {
                    rejected = false
                    openPicker()
                },
            ) { Text(stringResource(R.string.select_file)) }
        },
        dismissButton = { TextButton(onClick = { rejected = false }) { Text(stringResource(R.string.close_action)) } },
    )
}
