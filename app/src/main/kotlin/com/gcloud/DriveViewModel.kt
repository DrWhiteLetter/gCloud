package com.gcloud

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.FolderCreation
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ROOT_ID
import com.gcloud.icloud.ReauthenticationRequired
import com.gcloud.icloud.ServiceUnavailable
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class AccountPage { Checking, SignIn, Code, Drive }
internal enum class SortOrder(val label: String) { Name("Name"), Size("Größe"), Date("Datum") }
internal enum class Appearance(val label: String) { System("System"), Light("Hell"), Dark("Dunkel") }

internal data class Folder(val id: String, val name: String, val manageable: Boolean = true)
private val rootPath = listOf(Folder(ROOT_ID, "iCloud Drive"))

internal data class DriveState(
    val page: AccountPage = AccountPage.Checking,
    val accountBusy: Boolean = false,
    val accountMessage: String? = null,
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
    val upload: UploadState? = null,
    val change: ChangeReport? = null,
    val preview: PreviewState? = null,
) {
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

    fun restore() = accountAction {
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
            mutable.update {
                it.copy(page = if (reauth) AccountPage.SignIn else AccountPage.Checking,
                    accountMessage = if (reauth) "Bitte melde dich erneut an." else failure.description())
            }
        }
    }

    fun login(username: String, password: CharArray) {
        if (state.value.accountBusy) {
            password.fill('\u0000')
            return
        }
        accountAction {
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

    fun requestCode(id: String?, destination: String) = accountAction {
        withContext(Dispatchers.IO) { account.requestCode(id) }
        mutable.update { it.copy(codeDestination = destination) }
    }

    fun verifyCode(code: CharArray) {
        if (state.value.accountBusy) {
            code.fill('\u0000')
            return
        }
        accountAction {
            try {
                applySession(withContext(Dispatchers.IO) { account.verifyCode(code) })
            } finally {
                code.fill('\u0000')
            }
        }
    }

    fun logout() = accountAction {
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

    private fun accountAction(action: suspend () -> Unit) {
        if (state.value.accountBusy) return
        mutable.update { it.copy(accountBusy = true, accountMessage = null) }
        viewModelScope.launch {
            try {
                action()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (failure is ReauthenticationRequired) {
                    showSignIn("Bitte melde dich erneut an.")
                } else {
                    mutable.update { it.copy(accountMessage = failure.description()) }
                }
            } finally {
                mutable.update { it.copy(accountBusy = false) }
            }
        }
    }

    private fun applySession(session: SessionState) {
        when (session) {
            SessionState.SignedOut -> showSignIn()
            SessionState.ReauthenticationRequired -> showSignIn("Bitte melde dich erneut an.")
            is SessionState.Restored -> enterDrive()
        }
    }

    private fun showSignIn(message: String? = null) {
        mutable.update {
            it.copy(page = AccountPage.SignIn, accountMessage = message, challenge = null,
                codeDestination = null, path = rootPath, items = emptyList(), loading = false,
                folderError = null, accessBlocked = false, selected = null, transfer = null,
                selection = emptySet(), search = "", move = null, managementBusy = false,
                upload = null, change = null, preview = null)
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
            showSignIn("Deine iCloud-Sitzung ist abgelaufen. Bitte melde dich erneut an.")
            app.saf.notifyRoots()
            withContext(Dispatchers.IO) { app.downloads.clear() }
        }
    }

    private suspend fun stopDriveWork() {
        folderRequest++
        val jobs = listOfNotNull(listJob, downloadJob, managementJob, previewJob, pinJob)
        jobs.forEach { it.cancel() }
        jobs.joinAll()
        mutable.update { it.copy(loading = false, transfer = null) }
    }

    fun pick(item: DriveItem) {
        val current = state.value
        if (current.accountBusy || current.managementBusy || current.page != AccountPage.Drive) return
        if (current.selection.isNotEmpty()) toggleSelection(item)
        else if (item.isFolder) load(current.path + Folder(item.id, item.name, item.manageable))
        else if (current.move != null) return
        else mutable.update { it.copy(selected = item) }
    }

    fun dismissSelection() = mutable.update { it.copy(selected = null) }

    fun navigateTo(index: Int) {
        val current = state.value
        if (!current.accountBusy && !current.managementBusy && index in current.path.indices) load(current.path.take(index + 1))
    }

    fun refresh() {
        val current = state.value
        if (current.accountBusy || current.managementBusy) return
        if (!current.accessBlocked) {
            load(current.path)
            return
        }
        accountAction {
            when (withContext(Dispatchers.IO) { account.restore() }) {
                is SessionState.Restored -> load(current.path)
                else -> {
                    stopDriveWork()
                    showSignIn("Bitte melde dich erneut an.")
                    withContext(Dispatchers.IO) { app.downloads.clear() }
                }
            }
        }
    }

    private fun load(path: List<Folder>) {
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
                if (request == folderRequest) mutable.update { it.copy(items = items.distinctBy(DriveItem::id), loading = false) }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (request != folderRequest) return@launch
                if (failure is ReauthenticationRequired) {
                    // The account coroutine joins this request before clearing local files.
                    expired()
                } else {
                    mutable.update { it.copy(loading = false, folderError = failure.description(),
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
        manage {
            val result = drive.createFolder(parent, name)
            app.saf.changed(parent)
            when (result) {
                FolderCreation.Confirmed -> ChangeReport("Ordner erstellt.")
                FolderCreation.VisibleAfterUnconfirmedResponse -> {
                    Log.w("gCloudSupport", "Ordner anlegen: Ordner nach unklarer Antwort sichtbar")
                    ChangeReport("Ordner ist vorhanden.", listOf("gCloud hat die Ordnerliste nach einer unklaren iCloud-Antwort geprüft."))
                }
            }
        }
    }

    fun rename(item: DriveItem, name: String) {
        val parent = state.value.path.last().id
        manage {
            drive.rename(parent, item, name)
            app.saf.changed(parent, item.id)
            ChangeReport("Umbenannt.")
        }
    }

    fun trash(items: List<DriveItem>) {
        val parent = state.value.path.last().id
        manage {
            changeItems(items, "In den Papierkorb gelegt") {
                drive.trash(parent, it)
                app.saf.changed(parent, it.id)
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
        manage {
            val source = move.source.last().id
            changeItems(move.items, "Verschoben") {
                drive.move(source, it, target)
                app.saf.moved(it.id, source, target.last())
            }
        }
    }

    fun importFile(destination: String, uri: Uri) {
        if (state.value.path.last().id != destination || state.value.move != null) return
        manage(uploading = true) { ChangeReport("${uploadFile(destination, uri)} wurde hochgeladen.") }
    }

    fun importDrop(destination: String, uris: List<Uri>): Job? {
        val current = state.value
        if (current.path.last().id != destination || current.move != null || uris.isEmpty()) return null
        return manage(uploading = true) {
            var completed = 0
            var missingAccess = false
            val failures = mutableListOf<String>()
            for ((index, uri) in uris.withIndex()) {
                try {
                    uploadFile(destination, uri)
                    completed++
                } catch (_: SecurityException) {
                    missingAccess = true
                    failures += "Datei ${index + 1} konnte nicht gelesen werden."
                } catch (failure: Exception) {
                    if (failure is CancellationException || failure is ReauthenticationRequired) throw failure
                    failures += "Datei ${index + 1} · ${failure.description()}"
                }
            }
            ChangeReport("$completed von ${uris.size} Dateien hochgeladen.", failures, offerImport = missingAccess)
        }
    }

    private suspend fun uploadFile(destination: String, uri: Uri): String {
        val source = staging.inspect(uri)
        mutable.update { it.copy(upload = UploadState(source.name, "Datei vorbereiten")) }
        val file = staging.stage(source) { progress -> updateUpload("Datei vorbereiten", progress) }
        try {
            updateUpload("Hochladen", TransferProgress(0, file.length()))
            drive.uploadNew(destination, source.name, file, source.type) { progress ->
                updateUpload(if (progress.bytes == progress.total) "Upload wird bestätigt" else "Hochladen", progress)
            }
            app.saf.changed(destination)
            return source.name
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

    private fun manage(uploading: Boolean = false, action: suspend () -> ChangeReport): Job? {
        val current = state.value
        if (!current.canManage || current.page != AccountPage.Drive || managementJob?.isCompleted == false) return null
        mutable.update { it.copy(managementBusy = true, selected = null, selection = emptySet(), change = null) }
        managementJob = viewModelScope.launch {
            try {
                val report = withContext(Dispatchers.IO) { action() }
                mutable.update { it.copy(change = report) }
            } catch (failure: Exception) {
                when (failure) {
                    is CancellationException -> {
                        if (uploading && !state.value.accountBusy) mutable.update {
                            it.copy(change = ChangeReport("Upload abgebrochen. Prüfe den Ordner. Ein neuer Versuch beginnt von vorn."))
                        }
                        throw failure
                    }
                    is ReauthenticationRequired -> expired()
                    else -> mutable.update { it.copy(change = ChangeReport("Änderung fehlgeschlagen", listOf(failure.description()))) }
                }
            } finally {
                mutable.update { it.copy(managementBusy = false, upload = null) }
                val latest = state.value
                if (!latest.accountBusy && latest.page == AccountPage.Drive && latest.change?.requiresLogin != true) {
                    load(latest.path)
                }
            }
        }
        return managementJob
    }

    private suspend fun changeItems(items: List<DriveItem>, title: String, action: suspend (DriveItem) -> Unit): ChangeReport {
        val failures = mutableListOf<String>()
        var completed = 0
        for (item in items) {
            try {
                action(item)
                completed++
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                failures += "${item.name}: ${failure.description()}"
                if (failure is ReauthenticationRequired) {
                    failures += "Weitere Einträge wurden übersprungen. Melde dich erneut an."
                    return ChangeReport("$title: $completed von ${items.size}", failures, requiresLogin = true)
                }
            }
        }
        return ChangeReport("$title: $completed von ${items.size}", failures)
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
                    else -> mutable.update { if (it.preview === request) it.copy(preview = request.copy(error = failure.description())) else it }
                }
            }
        }
    }

    fun dismissPreview() {
        previewJob?.cancel()
        mutable.update { it.copy(preview = null) }
    }

    fun setGrid(value: Boolean) {
        preferences.edit().putBoolean("grid", value).apply()
        mutable.update { it.copy(grid = value) }
    }

    fun sortBy(order: SortOrder, descending: Boolean = state.value.descending) {
        preferences.edit().putString("sort", order.name).putBoolean("descending", descending).apply()
        mutable.update { it.copy(sort = order, descending = descending) }
    }

    fun setAppearance(value: Appearance) {
        preferences.edit().putString("appearance", value.name).apply()
        mutable.update { it.copy(appearance = value) }
    }

    fun pinOffline(item: DriveItem) {
        val current = state.value
        if (current.page != AccountPage.Drive || current.accountBusy || pinJob?.isCompleted == false) return
        pinJob = viewModelScope.launch {
            val report = try {
                withContext(Dispatchers.IO) { app.offline.pin(item, current.offlineLocation(item)) }
                ChangeReport("Die Datei findest du im Browser-Menü unter „Offline-Dateien“.")
            } catch (failure: IOException) {
                ChangeReport(failure.message ?: "Offline-Datei konnte nicht vorgemerkt werden.")
            }
            mutable.update { it.copy(change = report, selected = null, selection = emptySet()) }
        }
    }

    fun startDownload(item: DriveItem, parentId: String = state.value.path.last().id) {
        if (item.isFolder || state.value.accountBusy || state.value.managementBusy || state.value.page != AccountPage.Drive ||
            downloadJob?.isCompleted == false
        ) return
        mutable.update { it.copy(transfer = DownloadState(item, parentId)) }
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
                        finishTransfer(message = "Download abgebrochen.", canResume = canResume)
                        throw failure
                    }
                    is ReauthenticationRequired -> expired()
                    else -> {
                        val canResume = withContext(Dispatchers.IO) { app.downloads.canResume(item, accountId) }
                        finishTransfer(message = failure.description(), canResume = canResume)
                    }
                }
            }
        }
    }

    private fun finishTransfer(file: LocalDownload? = null, message: String? = null, canResume: Boolean = false) {
        mutable.update {
            val transfer = it.transfer
            it.copy(transfer = transfer?.copy(active = false, file = file, message = message,
                canResume = canResume))
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
    }

    fun dismissDownload() = mutable.update { it.copy(transfer = null) }
}

private fun Exception.description(): String = when (this) {
    is DriveConflict, is ReauthenticationRequired -> message.orEmpty()
    is ServiceUnavailable -> {
        Log.w("gCloudSupport", "HTTP 503 · $phase")
        message.orEmpty()
    }
    is UnconfirmedChange -> {
        val unavailable = cause as? ServiceUnavailable
        Log.w("gCloudSupport", if (unavailable == null) "iCloud-Änderung unbestätigt" else "HTTP 503 · ${unavailable.phase} · Änderung unbestätigt")
        message.orEmpty()
    }
    is WebAccessRequired -> "iCloud Drive wartet auf Webzugriff oder auf die Freigabe auf einem vertrauenswürdigen Apple-Gerät (ADP)."
    is ProtocolFailure -> message ?: "Der iCloud-Dienst konnte die Anfrage nicht abschließen."
    is DownloadSpaceException -> "Der freie Gerätespeicher oder das lokale Downloadlimit reicht für diese Datei nicht aus."
    is IOException -> "Der Vorgang konnte wegen eines Ein-/Ausgabefehlers nicht abgeschlossen werden."
    else -> "Der Vorgang konnte nicht abgeschlossen werden. Bitte versuche es erneut."
}
