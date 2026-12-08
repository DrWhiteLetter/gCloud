package com.gcloud

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import com.gcloud.icloud.DriveItem
import java.text.Collator
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DriveScreen(
    state: DriveState,
    model: DriveViewModel,
    sendFile: (LocalDownload, Boolean) -> String?,
    onPrivacy: () -> Unit,
    onOffline: () -> Unit,
) {
    var confirmLogout by remember { mutableStateOf(false) }
    var saveQueue by remember { mutableStateOf(false) }
    var showTrash by remember { mutableStateOf(false) }
    var nameRequest by remember { mutableStateOf<NameRequest?>(null) }
    var trashRequest by remember { mutableStateOf<List<DriveItem>>(emptyList()) }
    var selectionMenu by remember(state.selection) { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    val searchFocus = remember { FocusRequester() }
    var importDestination by rememberSaveable { mutableStateOf<String?>(null) }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val destination = importDestination
        importDestination = null
        if (uri != null && destination != null) model.importFile(destination, uri)
    }
    val openPicker = {
        importDestination = state.path.last().id
        importLauncher.launch(arrayOf("*/*"))
    }
    val busy = state.navigationBlocked
    val selection = state.items.filter { it.id in state.selection }
    BackHandler(enabled = state.selected != null || state.path.size > 1 || busy || selection.isNotEmpty() || state.move != null || searchOpen) {
        if (!busy) when {
            state.selected != null -> model.dismissSelection()
            selection.isNotEmpty() -> model.clearSelection()
            searchOpen -> { searchOpen = false; model.setSearch("") }
            state.path.size > 1 -> model.navigateTo(state.path.lastIndex - 1)
            state.move != null -> model.cancelMove()
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val showDetails = maxWidth >= 900.dp && state.selected != null
        Row(Modifier.fillMaxSize()) {
            if (wide) FolderRail(state, model)
            Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = if (wide) 24.dp else 12.dp)) {
                BrowserHeader(state, model, onLogout = { confirmLogout = true }, onSaveQueue = { saveQueue = true }, onSearch = {
                    searchOpen = !searchOpen
                    if (!searchOpen) model.setSearch("")
                }, onCreate = { nameRequest = NameRequest() }, onImport = openPicker, onPrivacy = onPrivacy,
                    onOffline = onOffline, onTrash = { showTrash = true })
                Breadcrumbs(state.path, !busy, model::navigateTo)
                if (searchOpen) {
                    OutlinedTextField(
                        state.search, model::setSearch, Modifier.fillMaxWidth().focusRequester(searchFocus),
                        label = { Text(stringResource(R.string.search_folder)) }, singleLine = true,
                        trailingIcon = if (state.search.isNotEmpty()) ({
                            IconButton(onClick = { model.setSearch("") }) {
                                Icon(Icons.Default.Close, stringResource(R.string.clear_search))
                            }
                        }) else null,
                    )
                    LaunchedEffect(Unit) { searchFocus.requestFocus() }
                }
                if (state.sharedImport.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Text(pluralStringResource(R.plurals.shared_files, state.sharedImport.size, state.sharedImport.size))
                        Row {
                            TextButton(onClick = model::cancelSharedImport) { Text(stringResource(R.string.cancel_action)) }
                            Button(enabled = state.canManage && state.move == null, onClick = model::confirmSharedImport) {
                                Text(stringResource(R.string.import_here))
                            }
                        }
                    }
                }
                if (selection.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = model::clearSelection) { Icon(Icons.Default.Close, stringResource(R.string.clear_selection)) }
                        Text(stringResource(R.string.selected_count, selection.size), Modifier.weight(1f))
                        DriveActionMenu(stringResource(R.string.selection_actions), state.canManage, selectionMenu, { selectionMenu = it }) {
                            val item = selection.singleOrNull()
                            if (item != null) EntryMenuItems(item, state, model,
                                onRename = { nameRequest = NameRequest(item) },
                                onTrash = { trashRequest = selection },
                                closeMenu = { selectionMenu = false },
                            ) else {
                                DropdownMenuItem(text = { Text(stringResource(R.string.move_entry)) }, onClick = {
                                    selectionMenu = false
                                    model.beginMove(selection)
                                })
                                DropdownMenuItem(text = { Text(stringResource(R.string.trash_entry)) }, onClick = {
                                    selectionMenu = false
                                    trashRequest = selection
                                })
                            }
                        }
                    }
                }
                state.move?.let { move ->
                    Column(Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.select_destination), style = MaterialTheme.typography.titleSmall)
                        Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = model::cancelMove) { Text(stringResource(R.string.cancel_action)) }
                            Button(
                                onClick = model::completeMove,
                                enabled = state.canManage && state.path != move.source &&
                                    move.items.none { item -> state.path.any { it.id == item.id } },
                            ) { Text(stringResource(R.string.move_here)) }
                        }
                    }
                }
                state.accountMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (busy && state.upload == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                DriveDropTarget(
                    state.canManage && state.move == null, state.path.last(), model, openPicker,
                    Modifier.weight(1f).fillMaxWidth(),
                ) {
                    PullToRefreshBox(
                        isRefreshing = state.loading,
                        onRefresh = { if (!state.accessBlocked) model.refresh() },
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        when {
                            state.loading -> Unit
                            state.folderError != null -> Column(
                                Modifier.align(Alignment.Center).padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(state.folderError, color = MaterialTheme.colorScheme.error)
                                Button(onClick = model::refresh, enabled = !state.accountBusy) {
                                    Text(if (state.accessBlocked) stringResource(R.string.check_access_again) else stringResource(R.string.try_again))
                                }
                            }
                            state.items.isEmpty() -> Text(stringResource(R.string.empty_folder), Modifier.align(Alignment.Center))
                            else -> Entries(state, model, onRename = { nameRequest = NameRequest(it) }, onTrash = { trashRequest = it })
                        }
                    }
                }
                state.upload?.let { UploadPanel(it, model::cancelUpload) }
                if (state.upload == null) state.operation?.let { OperationPanel(it) }
                state.transfer?.let { DownloadPanel(it, model, sendFile, busy) }
            }
            if (showDetails) {
                val item = requireNotNull(state.selected)
                Column(
                    Modifier.width(252.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.file_label), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        IconButton(onClick = model::dismissSelection) { Icon(Icons.Default.Close, stringResource(R.string.close_details)) }
                    }
                    Text(item.name, style = MaterialTheme.typography.titleMedium)
                    Text(itemMetadata(item))
                    FileDetailActions(item, state, model) { nameRequest = NameRequest(item) }
                    if (!item.isFolder) Button(enabled = !busy && state.transfer?.active != true, onClick = {
                        model.startDownload(item)
                    }) { Text(stringResource(R.string.download_file)) }
                    if (previewKind(item) != null) TextButton(onClick = { model.preview(item) }) { Text(stringResource(R.string.preview_file)) }
                }
            }
        }
        if (!showDetails) state.selected?.let { item ->
            AlertDialog(
                onDismissRequest = model::dismissSelection,
                title = { Text(item.name, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                text = {
                    Column {
                        Text(itemMetadata(item))
                        FileDetailActions(item, state, model) {
                            model.dismissSelection()
                            nameRequest = NameRequest(item)
                        }
                    }
                },
                confirmButton = {
                    if (!item.isFolder) Button(enabled = !busy && state.transfer?.active != true, onClick = {
                        model.startDownload(item)
                        model.dismissSelection()
                    }) { Text(stringResource(R.string.download_file)) }
                },
                dismissButton = {
                    if (previewKind(item) != null) TextButton(onClick = { model.preview(item) }) { Text(stringResource(R.string.preview_file)) }
                    TextButton(onClick = model::dismissSelection) { Text(stringResource(R.string.close_action)) }
                },
            )
        }
    }
    state.preview?.let { preview ->
        PreviewDialog(preview, model::dismissPreview) {
            model.dismissPreview()
            model.startDownload(preview.item)
        }
    }
    nameRequest?.let { request ->
        NameDialog(request, onDismiss = { nameRequest = null }) { name ->
            nameRequest = null
            if (request.item == null) model.createFolder(name) else model.rename(request.item, name)
        }
    }
    if (trashRequest.isNotEmpty()) TrashDialog(trashRequest, onDismiss = { trashRequest = emptyList() }) {
        model.trash(trashRequest)
        trashRequest = emptyList()
    }
    state.change?.let {
        ChangeDialog(it, model::dismissChange, onImport = if (it.offerImport && state.canManage) ({
            model.dismissChange()
            openPicker()
        }) else null, onCheck = if (it.pending.isNotEmpty() && !it.requiresLogin) model::checkWriteStatus else null)
    }
    if (showTrash) {
        val loadTrash = remember(model) { suspend { model.trashEntries() } }
        TrashBrowserDialog(loadTrash, model::restoreTrashEntry, close = { showTrash = false })
    }
    if (saveQueue) SaveQueueDialog(model::showSavedCopy) { saveQueue = false }
    if (confirmLogout) AlertDialog(
        onDismissRequest = { confirmLogout = false },
        title = { Text(stringResource(R.string.sign_out_question)) },
        text = { Text(stringResource(R.string.sign_out_explanation)) },
        confirmButton = {
            Button(onClick = {
                confirmLogout = false
                model.logout()
            }) { Text(stringResource(R.string.sign_out_action)) }
        },
        dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text(stringResource(R.string.cancel_action)) } },
    )
}

@Composable
private fun BrowserHeader(
    state: DriveState, model: DriveViewModel, onLogout: () -> Unit, onSearch: () -> Unit,
    onCreate: () -> Unit, onImport: () -> Unit, onSaveQueue: () -> Unit, onPrivacy: () -> Unit, onOffline: () -> Unit, onTrash: () -> Unit,
) {
    var settings by remember { mutableStateOf(false) }
    var sorting by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "iCloud Drive", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleLarge,
        )
        IconButton(onClick = onSearch, enabled = !state.accountBusy) {
            Icon(Icons.Default.Search, stringResource(R.string.search_folder))
        }
        Box {
            IconButton(onClick = { adding = true }, enabled = state.canManage && state.move == null) {
                Icon(Icons.Default.Add, stringResource(R.string.add_action))
            }
            DropdownMenu(expanded = adding, onDismissRequest = { adding = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.new_folder)) }, onClick = { adding = false; onCreate() })
                DropdownMenuItem(text = { Text(stringResource(R.string.upload_file)) }, onClick = { adding = false; onImport() })
            }
        }
        FilledTonalIconButton(onClick = { model.setGrid(!state.grid) }, enabled = !state.accountBusy) {
            if (state.grid) Icon(Icons.AutoMirrored.Filled.List, stringResource(R.string.list_view))
            else {
                val gridLabel = stringResource(R.string.grid_view)
                val color = MaterialTheme.colorScheme.onSecondaryContainer
                Canvas(Modifier.size(20.dp).semantics {
                    this.contentDescription = gridLabel
                }) {
                    val side = size.width * 0.41f
                    val far = size.width - side
                    listOf(Offset.Zero, Offset(far, 0f), Offset(0f, far), Offset(far, far)).forEach {
                        drawRoundRect(color, it, Size(side, side), CornerRadius(side / 5))
                    }
                }
            }
        }
        Box {
            IconButton(onClick = { settings = true }, enabled = !state.accountBusy) {
                Icon(Icons.Default.MoreVert, stringResource(R.string.browser_menu))
            }
            DropdownMenu(expanded = settings, onDismissRequest = { settings = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.refresh_folder)) }, onClick = { settings = false; model.refresh() },
                    leadingIcon = { Icon(Icons.Default.Refresh, null) }, enabled = !state.managementBusy)
                DropdownMenuItem(text = { Text(stringResource(R.string.trash_title)) }, onClick = {
                    settings = false
                    onTrash()
                }, enabled = !state.managementBusy)
                DropdownMenuItem(text = { Text(stringResource(R.string.offline_files)) }, onClick = { settings = false; onOffline() })
                if (com.gcloud.saf.SafWrites.supported) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.save_queue)) }, onClick = {
                        settings = false
                        onSaveQueue()
                    })
                }
                DropdownMenuItem(text = { Text(stringResource(R.string.sort_label, stringResource(state.sort.label))) }, onClick = {
                    settings = false
                    sorting = true
                })
                Appearance.entries.forEach { appearance ->
                    DropdownMenuItem(
                        text = { Text(if (appearance == state.appearance) "✓ " + stringResource(appearance.label) else stringResource(appearance.label)) },
                        onClick = { settings = false; model.setAppearance(appearance) },
                    )
                }
                HorizontalDivider()
                DropdownMenuItem(text = { Text(stringResource(R.string.privacy)) }, onClick = { settings = false; onPrivacy() })
                DropdownMenuItem(text = { Text(stringResource(R.string.sign_out)) }, onClick = { settings = false; onLogout() })
            }
            DropdownMenu(expanded = sorting, onDismissRequest = { sorting = false }) {
                SortOrder.entries.forEach { order ->
                    DropdownMenuItem(
                        text = { Text(if (state.sort == order) "✓ " + stringResource(order.label) else stringResource(order.label)) },
                        onClick = { sorting = false; model.sortBy(order) },
                    )
                }
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(if (state.descending) stringResource(R.string.sort_ascending) else stringResource(R.string.sort_descending)) },
                    onClick = { sorting = false; model.sortBy(state.sort, !state.descending) },
                )
            }
        }
    }
}

@Composable
private fun Breadcrumbs(path: List<Folder>, enabled: Boolean, navigate: (Int) -> Unit) {
    var expanded by remember(path) { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 52.dp)) {
        if (path.size > 1) {
            IconButton(enabled = enabled, onClick = { navigate(path.lastIndex - 1) }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.parent_folder))
            }
        }
        if (path.size > 2) Box {
            IconButton(enabled = enabled, onClick = { expanded = true }) {
                Icon(Icons.Default.MoreVert, stringResource(R.string.show_parents))
            }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                path.dropLast(1).forEachIndexed { index, folder ->
                    DropdownMenuItem(text = { Text(folder.name) }, onClick = {
                        expanded = false
                        navigate(index)
                    })
                }
            }
        }
        if (path.size == 2) TextButton(enabled = enabled, onClick = { navigate(0) }) { Text("iCloud Drive") }
        if (path.size > 1) Text("/", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            if (path.size == 1) stringResource(R.string.all_files) else path.last().name,
            Modifier.padding(start = 8.dp), style = MaterialTheme.typography.titleSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
    HorizontalDivider()
}

@Composable
private fun FileDetailActions(item: DriveItem, state: DriveState, model: DriveViewModel, rename: () -> Unit) {
    if (item.canPinOffline() && !state.accountBusy && state.move == null) {
        TextButton(onClick = { model.pinOffline(item) }) { Text(stringResource(R.string.save_offline)) }
    }
    if (item.manageable && state.canManage && state.move == null) {
        TextButton(onClick = rename) { Text(stringResource(R.string.rename_action)) }
    }
}

@Composable
private fun FolderRail(state: DriveState, model: DriveViewModel) {
    Surface(Modifier.width(184.dp).fillMaxHeight(), color = MaterialTheme.colorScheme.surfaceContainer) {
        LazyColumn(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                Text(stringResource(R.string.folder_label), Modifier.padding(horizontal = 12.dp, vertical = 18.dp),
                    style = MaterialTheme.typography.titleMedium)
            }
            items(state.path.size, key = { index -> state.path[index].id }) { index ->
                val folder = state.path[index]
                NavigationDrawerItem(
                    label = { Text(folder.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    icon = if (index == 0) ({ Icon(Icons.Default.Home, null) }) else null,
                    selected = index == state.path.lastIndex,
                    onClick = { model.navigateTo(index) },
                )
            }
            val byName = Collator.getInstance().apply { strength = Collator.PRIMARY }
            val folders = state.items.filter { it.isFolder }.sortedWith { a, b -> byName.compare(a.name, b.name) }
            items(folders, key = { it.id }) { folder ->
                NavigationDrawerItem(
                    label = { Text(folder.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    selected = false, onClick = { model.openFolder(folder) },
                )
            }
        }
    }
}

@Composable
private fun Entries(state: DriveState, model: DriveViewModel, onRename: (DriveItem) -> Unit, onTrash: (List<DriveItem>) -> Unit) {
    val items = remember(state.items, state.sort, state.descending, state.search) {
        val collation = Collator.getInstance().apply { strength = Collator.PRIMARY }
        val byName = Comparator<DriveItem> { left, right -> collation.compare(left.name, right.name) }
        val withinGroup = when (state.sort) {
            SortOrder.Name -> byName
            SortOrder.Size -> compareBy<DriveItem, Long?>(nullsLast(naturalOrder<Long>())) { it.size.takeIf { size -> size >= 0 } }
            SortOrder.Date -> compareBy<DriveItem, java.time.Instant?>(nullsLast(naturalOrder<java.time.Instant>())) {
                it.modifiedAt
            }
        }
        val sort = if (state.descending) withinGroup.reversed() else withinGroup
        state.items.filter { it.name.contains(state.search.trim(), ignoreCase = true) }
            .sortedWith(compareBy<DriveItem> { !it.isFolder }.then(sort).then(byName).thenBy { it.id })
    }
    if (items.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(stringResource(R.string.no_search_results)) }
        return
    }
    var anchor by rememberSaveable(state.path.last().id, state.search, state.sort, state.descending) {
        mutableStateOf<String?>(null)
    }
    val selectedItems = state.items.filter { it.id in state.selection }
    val entry: @Composable (DriveItem, Boolean) -> Unit = { item, tile ->
        val actionsEnabled = !state.accountBusy && !state.managementBusy && state.move == null
        val canSelect = actionsEnabled && state.canManage && item.manageable
        val select: ((Boolean) -> Unit)? = if (canSelect) ({ range ->
            val start = items.indexOfFirst { it.id == anchor && it.id in state.selection }
            if (range && start >= 0) {
                val end = items.indexOf(item)
                model.selectEntries(items.subList(minOf(start, end), maxOf(start, end) + 1))
            } else {
                anchor = item.id
                model.toggleSelection(item)
            }
        }) else null
        val renameItem = (if (selectedItems.isEmpty()) item else selectedItems.singleOrNull())
            ?.takeIf { actionsEnabled && state.canManage && it.manageable }
        val trashItems = selectedItems.ifEmpty { listOf(item) }
        Entry(
            item, tile, marked = item.id == state.selected?.id || item.id in state.selection,
            enabled = !state.navigationBlocked && (state.move == null || item.isFolder),
            actionsEnabled = actionsEnabled,
            onSelect = select,
            onSelectAll = if (actionsEnabled && state.canManage) ({ model.selectEntries(items) }) else null,
            onRename = renameItem?.let { ({ onRename(it) }) },
            onTrash = if (actionsEnabled && state.canManage && trashItems.all(DriveItem::manageable)) ({
                onTrash(trashItems)
            }) else null,
            onPick = { model.pick(item) },
        ) { closeMenu ->
            EntryMenuItems(item, state, model, { onRename(item) }, { onTrash(listOf(item)) }, closeMenu)
        }
    }
    key(state.path.last().id, state.grid) {
        if (state.grid) LazyVerticalGrid(
            columns = GridCells.Adaptive(144.dp),
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(items, key = { it.id }) { item ->
                entry(item, true)
            }
        } else LazyColumn(Modifier.fillMaxSize()) {
            items(items, key = { it.id }) { item ->
                entry(item, false)
                HorizontalDivider()
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Entry(
    item: DriveItem, tile: Boolean, marked: Boolean, enabled: Boolean, actionsEnabled: Boolean,
    onSelect: ((Boolean) -> Unit)?, onSelectAll: (() -> Unit)?, onRename: (() -> Unit)?,
    onTrash: (() -> Unit)?, onPick: () -> Unit, menuItems: @Composable (() -> Unit) -> Unit,
) {
    val clickLabel = stringResource(if (item.isFolder) R.string.open_folder else R.string.file_details)
    val holdLabel = stringResource(R.string.select_entry)
    var menuOpen by remember(actionsEnabled) { mutableStateOf(false) }
    val selectWithModifier by rememberUpdatedState(onSelect)
    val color = when {
        marked -> MaterialTheme.colorScheme.primaryContainer
        tile -> MaterialTheme.colorScheme.surfaceContainer
        else -> MaterialTheme.colorScheme.surface
    }
    Surface(
        modifier = Modifier.fillMaxWidth()
            .driveEntryKeys(onSelect, onSelectAll, onRename, onTrash, if (actionsEnabled) ({ menuOpen = true }) else null)
            .pointerInput(actionsEnabled) {
                if (!actionsEnabled) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type != PointerEventType.Press) continue
                        val keys = event.keyboardModifiers
                        if (event.buttons.isSecondaryPressed) {
                            event.changes.forEach { it.consume() }
                            menuOpen = true
                        } else if (event.buttons.isPrimaryPressed && (keys.isCtrlPressed || keys.isShiftPressed)) {
                            selectWithModifier?.let { select ->
                                event.changes.forEach { it.consume() }
                                select(keys.isShiftPressed)
                            }
                        }
                    }
                }
            }
            .semantics { selected = marked },
        shape = if (tile) MaterialTheme.shapes.large else MaterialTheme.shapes.small,
        color = color,
    ) {
        val content = Modifier.combinedClickable(enabled = enabled, role = Role.Button,
            onClickLabel = clickLabel,
            onClick = onPick, onLongClick = onSelect?.let { select -> { select(false) } },
            onLongClickLabel = holdLabel,
        )
        val menu: @Composable (Modifier) -> Unit = { anchor ->
            DriveActionMenu(stringResource(R.string.item_actions, item.name), actionsEnabled, menuOpen, { menuOpen = it }, anchor) {
                menuItems { menuOpen = false }
            }
        }
        if (tile) Box {
            Column(content.fillMaxWidth().heightIn(min = 114.dp).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                EntryIcon(item.isFolder)
                EntryText(item)
            }
            menu(Modifier.align(Alignment.TopEnd))
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            Row(content.weight(1f).heightIn(min = 60.dp).padding(12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                EntryIcon(item.isFolder)
                EntryText(item)
            }
            menu(Modifier.padding(end = 4.dp))
        }
    }
}

@Composable
private fun EntryText(item: DriveItem) {
    Column {
        Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(
            itemMetadata(item), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EntryIcon(folder: Boolean) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(32.dp)) {
        val w = size.width
        val h = size.height
        val outline = Path().apply {
            if (folder) {
                moveTo(w * 0.08f, h * 0.25f)
                lineTo(w * 0.42f, h * 0.25f)
                lineTo(w * 0.54f, h * 0.37f)
                lineTo(w * 0.92f, h * 0.37f)
                lineTo(w * 0.92f, h * 0.79f)
                lineTo(w * 0.08f, h * 0.79f)
            } else {
                moveTo(w * 0.23f, h * 0.10f)
                lineTo(w * 0.60f, h * 0.10f)
                lineTo(w * 0.80f, h * 0.30f)
                lineTo(w * 0.80f, h * 0.90f)
                lineTo(w * 0.23f, h * 0.90f)
            }
            close()
        }
        drawPath(outline, color.copy(alpha = 0.18f))
        drawPath(outline, color, style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx()))
    }
}

@Composable
private fun itemMetadata(item: DriveItem): String {
    val context = LocalContext.current
    val type = if (item.isFolder) stringResource(R.string.folder_label) else if (item.size >= 0) Formatter.formatShortFileSize(context, item.size)
        else stringResource(R.string.unknown_size)
    val date = item.modifiedAt?.let {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()).format(it)
    }
    return listOfNotNull(type, date).joinToString(" · ")
}

@Composable
private fun DownloadPanel(
    transfer: DownloadState,
    model: DriveViewModel,
    sendFile: (LocalDownload, Boolean) -> String?,
    busy: Boolean,
) {
    val context = LocalContext.current
    var launchError by remember(transfer) { mutableStateOf<String?>(null) }
    Surface(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(transfer.item.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall)
                if (transfer.active) TextButton(enabled = !busy, onClick = model::cancelDownload) { Text(stringResource(R.string.cancel_action)) }
                else IconButton(onClick = model::dismissDownload) { Icon(Icons.Default.Close, stringResource(R.string.close_download_status)) }
            }
            if (transfer.active) {
                if (transfer.restarted) {
                    Text(stringResource(R.string.download_restarts),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                val progress = transfer.progress
                val total = progress.total?.takeIf { it > 0 }
                val bytes = Formatter.formatShortFileSize(context, progress.bytes)
                if (total == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(bytes)
                } else {
                    val fraction = (progress.bytes.toDouble() / total).toFloat().coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    Text("$bytes / ${Formatter.formatShortFileSize(context, total)}")
                }
            } else {
                val file = transfer.file
                val message = launchError ?: transfer.message ?: stringResource(R.string.download_complete)
                Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                transfer.diagnostic?.let { CopyDiagnosis(it) }
                Row {
                    if (file != null) {
                        TextButton(enabled = !busy, onClick = { launchError = sendFile(file, false) }) { Text(stringResource(R.string.open_file)) }
                        TextButton(enabled = !busy, onClick = { launchError = sendFile(file, true) }) { Text(stringResource(R.string.share_file)) }
                    } else {
                        TextButton(enabled = !busy, onClick = { model.startDownload(transfer.item, transfer.parentId) }) {
                            Text(if (transfer.canResume) stringResource(R.string.resume_action) else stringResource(R.string.download_from_start))
                        }
                    }
                }
            }
        }
    }
}
