package com.gcloud

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.FolderCreation
import com.gcloud.icloud.ROOT_ID
import com.gcloud.icloud.ReauthenticationRequired
import com.gcloud.icloud.SessionState
import com.gcloud.icloud.TransferProgress
import com.gcloud.icloud.TwoFactorChallenge
import com.gcloud.icloud.UnconfirmedChange
import com.gcloud.icloud.WebAccessRequired
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class AccountPage { Checking, SignIn, Code, Drive }
internal enum class SortOrder(val label: Int) { Name(R.string.sort_name), Size(R.string.sort_size), Date(R.string.sort_date) }
internal enum class Appearance(val label: Int) { System(R.string.appearance_system), Light(R.string.appearance_light), Dark(R.string.appearance_dark) }

internal data class Folder(val id: String, val name: String, val manageable: Boolean = true)
private val rootPath = listOf(Folder(ROOT_ID, "iCloud Drive"))

internal data class DriveState(
    val page: AccountPage = AccountPage.Checking,
    val accountBusy: Boolean = false,
    val accountMessage: String? = null,
    val accountDiagnosis: String? = null,
    val challenge: TwoFactorChallenge? = null,
    val codeDestination: String? = null,
    val path: List<Folder> = rootPath,
    val items: List<DriveItem> = emptyList(),
    val loading: Boolean = false,
    val folderError: String? = null,
    val accessBlocked: Boolean = false,
    val selected: DriveItem? = null,
    val grid: Boolean = false,
    val sort: SortOrder = SortOrder.Name,
    val descending: Boolean = false,
    val appearance: Appearance = Appearance.System,
    val transfer: DownloadState? = null,
    val selection: Set<String> = emptySet(),
    val search: String = "",
    val move: PendingMove? = null,
    val managementBusy: Boolean = false,
    val importBusy: Boolean = false,
    val sharedImport: List<Uri> = emptyList(),
    val operation: String? = null,
    val upload: UploadState? = null,
    val change: ChangeReport? = null,
    val preview: PreviewState? = null,
) {
    val navigationBlocked get() = accountBusy || managementBusy && !importBusy
    val canManage get() = !accountBusy && !managementBusy && !loading && folderError == null && path.last().manageable
}

internal data class PendingMove(val source: List<Folder>, val items: List<DriveItem>)

internal fun DriveState.offlineLocation(item: DriveItem): OfflineLocation {
    val segments = path.drop(1).map(Folder::name) + item.name
    val remotePath = segments.takeIf { parts -> parts.none { it.isBlank() || it == "." || it == ".." || '/' in it } }
        ?.joinToString("/")
    return OfflineLocation(path.last().id, remotePath)
}

internal data class ChangeReport(
    val summary: String,
    val failures: List<String> = emptyList(),
    val requiresLogin: Boolean = false,
    val offerImport: Boolean = false,
    val pending: List<WriteCheck> = emptyList(),
    val confirmed: List<String> = emptyList(),
    val diagnostic: String? = null,
)
internal data class UploadState(val name: String, val phase: String, val progress: TransferProgress = TransferProgress(0, null))
internal data class PreviewState(val item: DriveItem, val file: FilePreview? = null, val error: String? = null)

internal data class DownloadState(
    val item: DriveItem,
    val parentId: String,
    val active: Boolean = true,
    val progress: TransferProgress = TransferProgress(0, item.size.takeIf { it >= 0 }),
    val file: LocalDownload? = null,
    val message: String? = null,
    val canResume: Boolean = false,
    val restarted: Boolean = false,
    val diagnostic: String? = null,
)

internal class DriveViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as GCloudApplication
    private val account get() = app.backend.account
    private val drive get() = app.backend.drive
    private val staging = UploadStaging(app.contentResolver, app.cacheDir)
    private val preferences = app.getSharedPreferences("browser", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(DriveState(
        grid = preferences.getBoolean("grid", false),
        sort = SortOrder.entries.firstOrNull { it.name == preferences.getString("sort", null) } ?: SortOrder.Name,
        descending = preferences.getBoolean("descending", false),
        appearance = Appearance.entries.firstOrNull { it.name == preferences.getString("appearance", null) }
            ?: Appearance.System,
    ))
    val state = mutable.asStateFlow()
    private var accountJob: Job? = null
    private var cancelSignInJob: Job? = null
    private var listJob: Job? = null
    private var downloadJob: Job? = null
    private var managementJob: Job? = null
    private var previewJob: Job? = null
    private var pinJob: Job? = null
    private var folderRequest = 0L

    init {
        restore()
        viewModelScope.launch {
            app.safWrites.commits.collect { parent ->
                val current = state.value
                if (current.page == AccountPage.Drive && current.path.last().id == parent &&
                    !current.accountBusy && !current.managementBusy && current.selection.isEmpty() && current.move == null
                ) refresh()
            }
        }
    }

    fun restore() = accountAction(app.getString(R.string.restore_session)) {
        try {
            val session = withContext(Dispatchers.IO) {
                app.downloads.prune()
                staging.clear()
                val restored = try {
                    account.restore()
                } catch (_: UnreadableSessionException) {
                    SessionState.ReauthenticationRequired
                }
                if (restored !is SessionState.Restored) app.downloads.clear()
                restored
            }
            applySession(session)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            val reauth = failure is ReauthenticationRequired || failure is UnreadableSessionException
            val feedback = failure.feedback(app, app.getString(R.string.restore_session))
            mutable.update {
                it.copy(page = if (reauth) AccountPage.SignIn else AccountPage.Checking,
                    accountMessage = feedback.message, accountDiagnosis = feedback.diagnostic)
            }
        }
    }

    fun login(username: String, password: CharArray) {
        if (state.value.accountBusy) {
            password.fill('\u0000')
            return
        }
        accountAction(app.getString(R.string.sign_in)) {
            try {
                val challenge = withContext(Dispatchers.IO) {
                    app.downloads.clear()
                    app.saf.changeAccount { account.login(username.trim(), password) }
                }
                if (challenge == null) enterDrive()
                else mutable.update { it.copy(page = AccountPage.Code, challenge = challenge, codeDestination = null) }
            } finally {
                password.fill('\u0000')
            }
        }
    }

    fun requestCode(id: String?, destination: String) = accountAction(app.getString(R.string.request_verification)) {
        withContext(Dispatchers.IO) { account.requestCode(id) }
        mutable.update { it.copy(codeDestination = destination) }
    }

    fun verifyCode(code: CharArray) {
        if (state.value.accountBusy) {
            code.fill('\u0000')
            return
        }
        accountAction(app.getString(R.string.check_verification)) {
            try {
                applySession(withContext(Dispatchers.IO) { account.verifyCode(code) })
            } finally {
                code.fill('\u0000')
            }
        }
    }

    fun logout() = accountAction(app.getString(R.string.sign_out)) {
        stopDriveWork()
        withContext(Dispatchers.IO) {
            app.saf.changeAccount {
                account.logout()
                app.offline.clear()
                app.downloads.clear()
                staging.clear()
            }
        }
        showSignIn()
    }

    fun cancelSignIn() {
        if (state.value.page != AccountPage.Code || cancelSignInJob?.isActive == true) return
        val previous = accountJob
        cancelSignInJob = viewModelScope.launch {
            previous?.cancelAndJoin()
            if (state.value.page == AccountPage.Code) accountAction(app.getString(R.string.cancel_sign_in)) {
                withContext(Dispatchers.IO) { app.saf.changeAccount { account.logout() } }
                showSignIn(app.getString(R.string.sign_in_canceled))
            }
        }
    }

    private fun accountAction(operation: String = "iCloud-Sitzung", action: suspend () -> Unit) {
        if (state.value.accountBusy) return
        mutable.update { it.copy(accountBusy = true, accountMessage = null, accountDiagnosis = null) }
        accountJob = viewModelScope.launch {
            try {
                action()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                val feedback = failure.feedback(app, operation)
                if (failure is ReauthenticationRequired) showSignIn(feedback.message)
                mutable.update { it.copy(accountMessage = feedback.message, accountDiagnosis = feedback.diagnostic) }
            } finally {
                mutable.update { it.copy(accountBusy = false) }
            }
        }
    }

    private fun applySession(session: SessionState) {
        when (session) {
            SessionState.SignedOut -> showSignIn()
            SessionState.ReauthenticationRequired -> showSignIn(app.getString(R.string.please_sign_in))
            is SessionState.Restored -> enterDrive()
        }
    }

    private fun showSignIn(message: String? = null) {
        mutable.update {
            it.copy(page = AccountPage.SignIn, accountMessage = message, accountDiagnosis = null, challenge = null,
                codeDestination = null, path = rootPath, items = emptyList(), loading = false,
                folderError = null, accessBlocked = false, selected = null, transfer = null,
                selection = emptySet(), search = "", move = null, managementBusy = false, importBusy = false,
                upload = null, operation = null, change = null, preview = null)
        }
    }

    private fun enterDrive() {
        mutable.update { it.copy(page = AccountPage.Drive, challenge = null, codeDestination = null) }
        app.saf.notifyRoots()
        viewModelScope.launch(Dispatchers.IO) {
            app.safWrites.schedulePending()
            app.offline.schedulePending()
        }
        load(rootPath)
    }

    private fun expired() {
        accountAction {
            stopDriveWork()
            showSignIn(app.getString(R.string.session_expired))
            app.saf.notifyRoots()
            withContext(Dispatchers.IO) { app.downloads.clear() }
        }
    }

    fun reauthenticate() = expired()

    private suspend fun stopDriveWork() {
        folderRequest++
        val jobs = listOfNotNull(listJob, downloadJob, managementJob, previewJob, pinJob)
        jobs.forEach { it.cancel() }
        jobs.joinAll()
        mutable.update { it.copy(loading = false, transfer = null) }
    }

    fun pick(item: DriveItem) {
        val current = state.value
        if (current.navigationBlocked || current.page != AccountPage.Drive) return
        if (current.selection.isNotEmpty()) toggleSelection(item)
        else if (item.isFolder) load(current.path + Folder(item.id, item.name, item.manageable))
        else if (current.move != null) return
        else mutable.update { it.copy(selected = item) }
    }

    fun openFolder(item: DriveItem) {
        val current = state.value
        if (!item.isFolder || current.navigationBlocked || current.page != AccountPage.Drive) return
        load(current.path + Folder(item.id, item.name, item.manageable))
    }

    fun dismissSelection() = mutable.update { it.copy(selected = null) }

    fun navigateTo(index: Int) {
        val current = state.value
        if (!current.navigationBlocked && index in current.path.indices) load(current.path.take(index + 1))
    }

    fun refresh() {
        val current = state.value
        if (current.navigationBlocked) return
        if (!current.accessBlocked) {
            load(current.path)
            return
        }
        accountAction(app.getString(R.string.check_icloud_access)) {
            when (withContext(Dispatchers.IO) { account.requestDriveAccess() }) {
                is SessionState.Restored -> load(current.path)
                else -> {
                    stopDriveWork()
                    showSignIn(app.getString(R.string.please_sign_in))
                    withContext(Dispatchers.IO) { app.downloads.clear() }
                }
            }
        }
    }

    fun showSavedCopy(path: List<Folder>, item: DriveItem) {
        if (state.value.page == AccountPage.Drive && !state.value.accountBusy && !state.value.managementBusy) {
            mutable.update { it.copy(search = "", move = null) }
            load(path, select = item.id)
        }
    }

    private fun load(path: List<Folder>, select: String? = null) {
        val request = ++folderRequest
        listJob?.cancel()
        previewJob?.cancel()
        mutable.update {
            it.copy(path = path, items = emptyList(), loading = true, folderError = null, accessBlocked = false,
                selected = null, selection = emptySet(), search = it.search.takeIf { _ -> path == it.path }.orEmpty(), preview = null)
        }
        listJob = viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) { drive.listFolder(path.last().id) }
                if (request == folderRequest) mutable.update {
                    it.copy(items = items.distinctBy(DriveItem::id), loading = false,
                        selected = items.firstOrNull { item -> item.id == select })
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (request != folderRequest) return@launch
                if (failure is ReauthenticationRequired) {
                    // The account coroutine joins this request before clearing local files.
                    expired()
                } else {
                    mutable.update { it.copy(loading = false, folderError = failure.localizedDetail(app),
                        accessBlocked = failure is WebAccessRequired) }
                }
            }
        }
    }

    fun setSearch(query: String) = mutable.update { it.copy(search = query) }

    fun toggleSelection(item: DriveItem) {
        if (!state.value.canManage || state.value.move != null || !item.manageable) return
        mutable.update {
            it.copy(selected = null, selection = if (item.id in it.selection) it.selection - item.id else it.selection + item.id)
        }
    }

    fun selectEntries(items: List<DriveItem>) {
        val current = state.value
        if (!current.canManage || current.move != null) return
        val ids = items.filter(DriveItem::manageable).map(DriveItem::id)
        mutable.update { it.copy(selected = null, selection = it.selection + ids) }
    }

    fun clearSelection() = mutable.update { it.copy(selection = emptySet()) }

    fun createFolder(name: String) {
        val parent = state.value.path.last().id
        val operation = app.getString(R.string.create_folder_operation)
        manage(operation) {
            var creation: FolderCreation? = null
            val check = WriteCheck(name) {
                val visible = drive.listFolder(parent).any { it.isFolder && it.name == name }
                if (visible) app.saf.changed(parent)
                visible
            }
            val result = performWrite(operation, check) {
                creation = drive.createFolder(parent, name)
                app.saf.changed(parent)
            }
            val title = if (creation == FolderCreation.Confirmed) app.getString(R.string.folder_created) else app.getString(R.string.folder_exists)
            writeReport(title, listOf(result))
        }
    }

    fun rename(item: DriveItem, name: String) {
        val parent = state.value.path.last().id
        val operation = app.getString(R.string.rename_action)
        manage(operation) {
            val check = WriteCheck(name) {
                val visible = drive.listFolder(parent).any { it.id == item.id && it.name == name }
                if (visible) app.saf.changed(parent, item.id)
                visible
            }
            val result = performWrite(operation, check) {
                drive.rename(parent, item, name)
                app.saf.changed(parent, item.id)
            }
            writeReport(app.getString(R.string.renamed), listOf(result))
        }
    }

    fun trash(items: List<DriveItem>) {
        val parent = state.value.path.last().id
        val operation = app.getString(R.string.trash_operation)
        manage(operation) {
            changeItems(items, operation, app.getString(R.string.trashed)) { item ->
                val check = WriteCheck(item.name) {
                    val confirmed = drive.isInTrash(item.id)
                    if (confirmed) app.saf.changed(parent, item.id)
                    confirmed
                }
                performWrite(operation, check) {
                    drive.trash(parent, item)
                    app.saf.changed(parent, item.id)
                }
            }
        }
    }

    suspend fun trashEntries(): List<DriveItem> = withContext(Dispatchers.IO) { drive.listTrash() }

    fun restoreTrashEntry(item: DriveItem) {
        manage(app.getString(R.string.restore_item), allowOutsideFolder = true) {
            try {
                drive.restoreFromTrash(item)
                app.saf.changed(ROOT_ID, item.id)
                ChangeReport(app.getString(R.string.restored_done), confirmed = listOf(item.name))
            } catch (failure: UnconfirmedChange) {
                val feedback = failure.feedback(app, app.getString(R.string.restore_item))
                ChangeReport(app.getString(R.string.restore_unclear), listOf(
                    app.getString(R.string.check_before_restore),
                ), diagnostic = feedback.diagnostic)
            }
        }
    }

    fun beginMove(items: List<DriveItem>) {
        val current = state.value
        if (!current.canManage || items.isEmpty()) return
        mutable.update { it.copy(move = PendingMove(it.path, items), selected = null, selection = emptySet(), search = "") }
    }

    fun cancelMove() = mutable.update { it.copy(move = null) }

    fun completeMove() {
        val current = state.value
        val move = current.move ?: return
        if (!current.canManage || move.source == current.path) return
        val target = current.path.map(Folder::id)
        if (move.items.any { it.id in target }) return
        cancelMove()
        val operation = app.getString(R.string.move_entry)
        manage(operation) {
            val source = move.source.last().id
            val destination = target.last()
            changeItems(move.items, operation, app.getString(R.string.moved)) { item ->
                val check = WriteCheck(item.name) {
                    val visible = drive.listFolder(destination).any { it.id == item.id }
                    if (visible) app.saf.moved(item.id, source, destination)
                    visible
                }
                performWrite(operation, check) {
                    drive.move(source, item, target)
                    app.saf.moved(item.id, source, destination)
                }
            }
        }
    }

    fun receiveSharedFiles(files: List<Uri>) {
        if (files.isEmpty()) return
        mutable.update { it.copy(sharedImport = files) }
    }

    fun cancelSharedImport() = mutable.update { it.copy(sharedImport = emptyList()) }

    fun confirmSharedImport() {
        val current = state.value
        if (importDrop(current.path.last().id, current.sharedImport) != null) cancelSharedImport()
    }

    fun importFile(destination: String, uri: Uri) {
        if (state.value.path.last().id != destination || state.value.move != null) return
        manage(app.getString(R.string.import_file_operation), uploading = true, refreshFolder = destination) {
            writeReport(app.getString(R.string.uploaded), listOf(uploadFile(destination, uri)))
        }
    }

    fun importDrop(destination: String, uris: List<Uri>): Job? {
        val current = state.value
        if (current.path.last().id != destination || current.move != null || uris.isEmpty()) return null
        return manage(app.getString(R.string.import_files_operation), uploading = true, refreshFolder = destination) {
            val results = mutableListOf<WriteResult>()
            var missingAccess = false
            var diagnostic: String? = null
            val failures = mutableListOf<String>()
            for ((index, uri) in uris.withIndex()) {
                try {
                    results += uploadFile(destination, uri)
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    val feedback = failure.feedback(app, app.getString(R.string.import_files_operation))
                    diagnostic = feedback.diagnostic
                    if (failure is SecurityException) missingAccess = true
                    failures += app.getString(R.string.import_error, index + 1, feedback.message)
                    if (failure is ReauthenticationRequired) {
                        return@manage writeReport(app.getString(R.string.uploaded), results, failures, uris.size,
                            requiresLogin = true, diagnostic = diagnostic)
                    }
                }
            }
            writeReport(app.getString(R.string.uploaded), results, failures, uris.size, diagnostic = diagnostic)
                .copy(offerImport = missingAccess)
        }
    }

    private suspend fun uploadFile(destination: String, uri: Uri): WriteResult {
        val source = staging.inspect(uri)
        mutable.update { it.copy(upload = UploadState(source.name, app.getString(R.string.prepare_file))) }
        val file = staging.stage(source) { progress -> updateUpload(app.getString(R.string.prepare_file), progress) }
        try {
            updateUpload(app.getString(R.string.uploading), TransferProgress(0, file.length()))
            var remoteId: String? = null
            val size = file.length()
            val check = WriteCheck(source.name) {
                val id = remoteId
                val visible = id != null && drive.listFolder(destination).any { it.id == id && it.size == size }
                if (visible) app.saf.changed(destination)
                visible
            }
            try {
                return performWrite(app.getString(R.string.import_file_operation), check) {
                    drive.uploadNew(destination, source.name, file, source.type, beforeCommit = { remoteId = it }) { progress ->
                        updateUpload(if (progress.bytes == progress.total) app.getString(R.string.confirming_upload) else app.getString(R.string.uploading), progress)
                    }
                    app.saf.changed(destination)
                }
            } catch (failure: CancellationException) {
                if (remoteId != null && !state.value.accountBusy) {
                    mutable.update { it.copy(change = ChangeReport(app.getString(R.string.upload_interrupted), pending = listOf(check))) }
                }
                throw failure
            }
        } finally {
            file.delete()
        }
    }

    private fun updateUpload(phase: String, progress: TransferProgress) {
        mutable.update { it.copy(upload = it.upload?.copy(phase = phase, progress = progress)) }
    }

    fun cancelUpload() {
        if (state.value.upload != null) managementJob?.cancel()
    }

    fun dismissChange() {
        val requiresLogin = state.value.change?.requiresLogin == true
        mutable.update { it.copy(change = null) }
        if (requiresLogin) expired()
    }

    fun checkWriteStatus() {
        val report = state.value.change ?: return
        if (report.pending.isEmpty()) return
        manage(app.getString(R.string.check_status), allowOutsideFolder = true) {
            val confirmed = mutableListOf<String>()
            val pending = report.pending.filter { check ->
                if (check.confirmed()) {
                    confirmed += check.name
                    false
                } else true
            }
            report.copy(summary = if (pending.isEmpty()) app.getString(R.string.status_confirmed) else app.getString(R.string.status_still_unclear),
                pending = pending, confirmed = report.confirmed + confirmed)
        }
    }

    private fun manage(
        operation: String,
        uploading: Boolean = false,
        allowOutsideFolder: Boolean = false,
        refreshFolder: String? = null,
        action: suspend () -> ChangeReport,
    ): Job? {
        val current = state.value
        if (current.page != AccountPage.Drive || current.accountBusy || current.managementBusy ||
            !allowOutsideFolder && !current.canManage || managementJob?.isCompleted == false
        ) return null
        mutable.update { it.copy(managementBusy = true, importBusy = uploading, operation = operation, selected = null, selection = emptySet(), change = null) }
        managementJob = viewModelScope.launch {
            try {
                val report = withContext(Dispatchers.IO) { action() }
                mutable.update { it.copy(change = report) }
            } catch (failure: Exception) {
                when (failure) {
                    is CancellationException -> {
                        if (uploading && !state.value.accountBusy) mutable.update {
                            it.copy(change = it.change ?: ChangeReport(app.getString(R.string.upload_canceled)))
                        }
                        throw failure
                    }
                    is ReauthenticationRequired -> expired()
                    else -> {
                        val feedback = failure.feedback(app, operation, state.value.upload?.phase ?: operation)
                        mutable.update {
                            it.copy(change = ChangeReport(app.getString(R.string.operation_failed), listOf(feedback.message),
                                diagnostic = feedback.diagnostic))
                        }
                    }
                }
            } finally {
                mutable.update { it.copy(managementBusy = false, importBusy = false, operation = null, upload = null) }
                val latest = state.value
                if (!latest.accountBusy && latest.page == AccountPage.Drive && latest.change?.requiresLogin != true &&
                    (refreshFolder == null || refreshFolder == latest.path.last().id)
                ) {
                    load(latest.path)
                }
            }
        }
        return managementJob
    }

    private suspend fun changeItems(
        items: List<DriveItem>,
        operation: String,
        title: String,
        action: suspend (DriveItem) -> WriteResult,
    ): ChangeReport {
        val failures = mutableListOf<String>()
        val results = mutableListOf<WriteResult>()
        var diagnostic: String? = null
        for ((index, item) in items.withIndex()) {
            try {
                mutable.update { it.copy(operation = app.getString(R.string.operation_count, operation, index + 1, items.size)) }
                results += action(item)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                val feedback = failure.feedback(app, operation)
                diagnostic = feedback.diagnostic
                failures += "${item.name}: ${feedback.message}"
                if (failure is ReauthenticationRequired) {
                    failures += items.drop(index + 1).map { app.getString(R.string.skipped_item, it.name) }
                    return writeReport(title, results, failures, items.size, requiresLogin = true, diagnostic = diagnostic)
                }
            }
        }
        return writeReport(title, results, failures, items.size, diagnostic = diagnostic)
    }

    private fun writeReport(
        title: String,
        results: List<WriteResult>,
        failures: List<String> = emptyList(),
        total: Int = results.size,
        requiresLogin: Boolean = false,
        diagnostic: String? = null,
    ): ChangeReport {
        val confirmed = results.filterIsInstance<WriteResult.Confirmed>().map { it.name }
        val uncertain = results.filterIsInstance<WriteResult.Uncertain>()
        val summary = when {
            total > 1 -> app.getString(R.string.result_count, title, confirmed.size, total)
            confirmed.isNotEmpty() -> "$title."
            uncertain.isNotEmpty() -> app.getString(R.string.outcome_unclear)
            else -> app.getString(R.string.operation_failed)
        }
        return ChangeReport(summary, failures, requiresLogin, pending = uncertain.map { it.check },
            confirmed = confirmed, diagnostic = diagnostic ?: uncertain.firstOrNull()?.let { it.failure.feedback(app, it.operation).diagnostic })
    }

    fun preview(item: DriveItem) {
        if (previewKind(item) == null || state.value.accountBusy) return
        previewJob?.cancel()
        val request = PreviewState(item)
        mutable.update { it.copy(preview = request, selected = null) }
        previewJob = viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) { loadPreview(drive, item) }
                mutable.update { if (it.preview === request) it.copy(preview = request.copy(file = file)) else it }
            } catch (failure: Exception) {
                when (failure) {
                    is CancellationException -> throw failure
                    is ReauthenticationRequired -> expired()
                    else -> mutable.update { if (it.preview === request) it.copy(preview = request.copy(error = failure.localizedDetail(app))) else it }
                }
            }
        }
    }

    fun dismissPreview() {
        previewJob?.cancel()
        mutable.update { it.copy(preview = null) }
    }

    fun setGrid(value: Boolean) {
        preferences.edit { putBoolean("grid", value) }
        mutable.update { it.copy(grid = value) }
    }

    fun sortBy(order: SortOrder, descending: Boolean = state.value.descending) {
        preferences.edit {
            putString("sort", order.name)
            putBoolean("descending", descending)
        }
        mutable.update { it.copy(sort = order, descending = descending) }
    }

    fun setAppearance(value: Appearance) {
        preferences.edit { putString("appearance", value.name) }
        mutable.update { it.copy(appearance = value) }
    }

    fun pinOffline(item: DriveItem) {
        val current = state.value
        if (current.page != AccountPage.Drive || current.accountBusy || pinJob?.isCompleted == false) return
        pinJob = viewModelScope.launch {
            val report = try {
                withContext(Dispatchers.IO) { app.offline.pin(item, current.offlineLocation(item)) }
                ChangeReport(app.getString(R.string.offline_saved_location))
            } catch (failure: IOException) {
                ChangeReport(failure.localizedDetail(app))
            }
            mutable.update { it.copy(change = report, selected = null, selection = emptySet()) }
        }
    }

    fun startDownload(item: DriveItem, parentId: String = state.value.path.last().id) {
        if (item.isFolder || state.value.navigationBlocked || state.value.page != AccountPage.Drive ||
            downloadJob?.isCompleted == false
        ) return
        mutable.update { current ->
            val restarting = current.transfer?.let { it.item.id == item.id && !it.active && it.file == null && !it.canResume } == true
            current.copy(transfer = DownloadState(item, parentId, restarted = restarting))
        }
        downloadJob = viewModelScope.launch {
            var accountId: String? = null
            try {
                val file = withContext(Dispatchers.IO) {
                    accountId = account.cachedAccountId()
                    app.downloads.download(drive, item, accountId, parentId, onRestart = {
                        mutable.update { it.copy(transfer = it.transfer?.copy(restarted = true)) }
                    }) { update ->
                        mutable.update { current ->
                            val progress = update.copy(total = update.total ?: item.size.takeIf { it > 0 })
                            current.copy(transfer = current.transfer?.copy(progress = progress))
                        }
                    }
                }
                finishTransfer(file = file)
            } catch (failure: Exception) {
                when (failure) {
                    is CancellationException -> {
                        val canResume = withContext(NonCancellable + Dispatchers.IO) {
                            app.downloads.canResume(item, accountId)
                        }
                        finishTransfer(message = app.getString(R.string.download_canceled), canResume = canResume)
                        throw failure
                    }
                    is ReauthenticationRequired -> expired()
                    else -> {
                        val canResume = withContext(Dispatchers.IO) { app.downloads.canResume(item, accountId) }
                        val feedback = failure.feedback(app, app.getString(R.string.download_operation), app.getString(R.string.download_file_phase))
                        finishTransfer(message = feedback.message, canResume = canResume, diagnostic = feedback.diagnostic)
                    }
                }
            }
        }
    }

    private fun finishTransfer(
        file: LocalDownload? = null, message: String? = null, canResume: Boolean = false, diagnostic: String? = null,
    ) {
        mutable.update {
            val transfer = it.transfer
            it.copy(transfer = transfer?.copy(active = false, file = file, message = message,
                canResume = canResume, diagnostic = diagnostic))
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
    }

    fun dismissDownload() = mutable.update { it.copy(transfer = null) }
}
