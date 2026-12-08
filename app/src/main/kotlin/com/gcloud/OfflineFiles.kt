package com.gcloud

import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.AtomicFile
import androidx.core.content.FileProvider
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ReauthenticationRequired
import com.gcloud.icloud.WebAccessRequired
import com.gcloud.saf.digestKey
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal enum class OfflineStatus(val label: Int) {
    Queued(R.string.offline_queued),
    Checking(R.string.offline_checking),
    Downloading(R.string.offline_downloading),
    AwaitingLogin(R.string.offline_wait_login),
    Canceled(R.string.offline_canceled),
    CheckFailed(R.string.offline_check_failed),
    Ready(R.string.offline_ready),
    Changed(R.string.offline_changed),
    Missing(R.string.offline_missing),
    Failed(R.string.operation_failed),
}

internal data class OfflineCopy(val key: String, val name: String, val revision: String, val size: Long)

internal data class OfflineEntry(
    val itemId: String,
    val name: String,
    val location: OfflineLocation = OfflineLocation(null),
    val copy: OfflineCopy? = null,
    val status: OfflineStatus = OfflineStatus.Queued,
    val targetRevision: String? = null,
    val request: String? = null,
    val detail: String? = null,
    val diagnostic: String? = null,
)

internal data class OfflineShelf(
    val entries: List<OfflineEntry> = emptyList(),
    val used: Long = 0,
    val message: String? = null,
)

/** One encrypted-session account owns the shelf. Only committed snapshots are exposed by FileProvider. */
internal class OfflineFiles(private val app: GCloudApplication) {
    private val root = app.filesDir.resolve("drive-offline")
    private val copies = root.resolve("copies")
    private val staging = root.resolve("staging")
    private val catalog = AtomicFile(root.resolve("catalog.json"))
    private val authority = "${app.packageName}.downloads"
    private val transfers = Mutex()
    private val changes = MutableStateFlow(0L)
    val updates = changes.asStateFlow()
    private var initialized = false
    private val active = mutableMapOf<String, OfflineStatus>()

    @Synchronized
    fun shelf(): OfflineShelf {
        val account = localAccount() ?: return OfflineShelf()
        return try {
            val entries = readEntries(account)
            val display = entries.map { entry ->
                val running = active[entry.request]
                if (running == null) entry else entry.copy(status = running, detail = null, diagnostic = null)
            }
            OfflineShelf(display.sortedBy(OfflineEntry::name), entries.sumOf { it.copy?.size ?: 0 })
        } catch (_: IOException) {
            OfflineShelf(message = app.getString(R.string.offline_open_shelf_failed))
        }
    }

    @Synchronized
    fun pin(item: DriveItem, location: OfflineLocation) {
        if (!item.canPinOffline()) throw UserFacingIOException(R.string.offline_revision_unknown)
        if (item.size > OFFLINE_BUDGET) throw UserFacingIOException(R.string.offline_over_limit)
        val account = requireAccount()
        val entries = readEntries(account)
        val current = entries.firstOrNull { it.itemId == item.id }
        if (current?.copy?.let { it.revision == item.revision && it.size == item.size && validFile(it) != null } == true) {
            if (current.location != location) replace(account, entries, current.copy(location = location))
            return
        }
        if (current == null && entries.size >= MAX_ENTRIES) throw UserFacingIOException(R.string.offline_max_entries)
        val entry = (current ?: OfflineEntry(item.id, item.name)).copy(location = location)
        enqueue(account, entries, entry, item.revision)
    }

    @Synchronized
    fun checkAll(onlyReady: Boolean = false) {
        val account = requireAccount()
        val entries = readEntries(account)
        val updated = entries.map { entry ->
            if (entry.copy != null && entry.request == null && (!onlyReady || entry.status == OfflineStatus.Ready)) {
                queued(entry, null)
            } else entry
        }
        if (updated != entries) save(account, updated)
        updated.filter { it.request != null }.forEach { schedule(account, requireNotNull(it.request)) }
    }

    @Synchronized
    fun retry(itemId: String, revision: String?, locationHint: OfflineLocation?) {
        val account = requireAccount()
        val entries = readEntries(account)
        val entry = entries.firstOrNull { it.itemId == itemId && it.request == null } ?: return
        if (revision != null && revision != entry.targetRevision) {
            throw UserFacingIOException(R.string.offline_offer_changed)
        }
        enqueue(account, entries, entry.copy(location = locationHint ?: entry.location), revision)
    }

    @Synchronized
    fun cancel(itemId: String) {
        val account = requireAccount()
        val entries = readEntries(account)
        val entry = entries.firstOrNull { it.itemId == itemId } ?: return
        val id = entry.request ?: return
        replace(account, entries, entry.copy(status = OfflineStatus.Canceled, request = null,
            detail = null, diagnostic = null))
        WorkManager.getInstance(app).cancelUniqueWork(workName(id))
    }

    @Synchronized
    private fun showWork(id: String, status: OfflineStatus?) {
        if (status == null) active.remove(id) else active[id] = status
        changes.value++
    }

    @Synchronized
    fun open(itemId: String): LocalDownload {
        val account = requireAccount()
        val copy = readEntries(account).firstOrNull { it.itemId == itemId }?.copy
            ?: throw UserFacingFileNotFound(R.string.offline_not_saved)
        val file = validFile(copy) ?: throw UserFacingFileNotFound(R.string.offline_copy_missing)
        return LocalDownload(uri(file), copy.name)
    }

    @Synchronized
    fun openGranted(uri: Uri, mode: String, open: () -> ParcelFileDescriptor?): ParcelFileDescriptor? {
        val permitted = mode == "r" && localAccount()?.let { account ->
            readEntries(account).any { entry -> entry.copy?.let(::validFile)?.let(::uri) == uri }
        } == true
        if (!permitted) throw UserFacingFileNotFound(R.string.offline_grant_ended)
        return open()
    }

    @Synchronized
    fun remove(itemId: String) {
        val account = requireAccount()
        val entries = readEntries(account)
        val entry = entries.firstOrNull { it.itemId == itemId } ?: return
        save(account, entries.filterNot { it.itemId == itemId })
        entry.copy?.let(::removeCopy)
        entry.request?.let { WorkManager.getInstance(app).cancelUniqueWork(workName(it)) }
        if (entries.none { it.itemId != itemId && it.copy != null }) cancelChecks()
    }

    @Synchronized
    fun clear() {
        // Remove the authorization record first. Open URI grants are checked against this record.
        catalog.delete()
        changes.value++
        cancelChecks()
        copies.listFiles().orEmpty().forEach(::removeDirectory)
        if (!root.deleteRecursively()) throw UserFacingIOException(R.string.offline_remove_failed)
        initialized = false
    }

    @Synchronized
    fun schedulePending() {
        val account = localAccount() ?: return
        if (app.backend.account.cachedAccountId()?.let(::digestKey) != account) return
        try {
            val entries = readEntries(account)
            entries.mapNotNull(OfflineEntry::request).forEach { schedule(account, it) }
            if (entries.any { it.copy != null }) scheduleChecks()
        } catch (_: IOException) {
            // Keep the catalog for recovery or explicit removal instead of resetting it on a read error.
        }
    }

    suspend fun perform(account: String, id: String, attempt: Int): Boolean = transfers.withLock {
        val entry = request(account, id) ?: return@withLock false
        var step = R.string.check_session
        showWork(id, OfflineStatus.Checking)
        try {
            app.saf.read(null) { root ->
                if (app.saf.index.account(root) != account || request(account, id) == null) return@read
                val drive = app.backend.drive
                step = R.string.check_file_version
                val latest = drive.resolveOfflineItem(entry.itemId, entry.location)
                when {
                    latest == null -> finish(account, id, OfflineStatus.Missing)
                    !latest.canPinOffline() -> finish(account, id, OfflineStatus.Failed, detail = app.storeText { it.getString(R.string.offline_revision_unknown) })
                    entry.targetRevision == null && entry.copy?.let {
                        it.revision == latest.revision && it.size == latest.size && validFile(it) != null
                    } == true ->
                        finish(account, id, OfflineStatus.Ready)
                    latest.revision != entry.targetRevision -> revisionChanged(account, id, latest)
                    else -> {
                        step = R.string.offline_create_temp
                        val stage = createStage(latest.size)
                        try {
                            step = R.string.offline_download_verify
                            showWork(id, OfflineStatus.Downloading)
                            writeOfflineSnapshot(drive, latest, stage, entry.location)
                            step = R.string.offline_commit
                            commit(account, id, latest, stage)
                        } catch (failure: OfflineRevisionChanged) {
                            revisionChanged(account, id, failure.latest)
                        } catch (_: DriveConflict) {
                            revisionChanged(account, id, drive.resolveOfflineItem(entry.itemId, entry.location))
                        } finally {
                            stage.delete()
                        }
                    }
                }
            }
            false
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: IOException) {
            val auth = failure is ReauthenticationRequired || failure is WebAccessRequired ||
                failure is FileNotFoundException && step == R.string.check_session
            if (auth) {
                val cause = if (failure is FileNotFoundException) ReauthenticationRequired() else failure
                awaitLogin(account, id, cause, step)
                return@withLock false
            }
            val canRetry = failure !is ProtocolFailure && failure !is FileNotFoundException && failure !is OfflineSpaceException
            if (canRetry && attempt < 3) return@withLock true
            val status = if (step == R.string.check_file_version) OfflineStatus.CheckFailed else OfflineStatus.Failed
            finish(account, id, status, entry.targetRevision,
                app.storeText { failure.feedback(it, it.getString(R.string.offline_operation), it.getString(step)).message },
                app.storeText { failure.feedback(it, it.getString(R.string.offline_operation), it.getString(step)).diagnostic })

            false
        } finally {
            showWork(id, null)
        }
    }

    @Synchronized
    private fun awaitLogin(account: String, id: String, failure: Exception, step: Int) {
        val entry = request(account, id) ?: return
        replace(account, readEntries(account), entry.copy(status = OfflineStatus.AwaitingLogin,
            detail = app.storeText { failure.feedback(it, it.getString(R.string.offline_operation), it.getString(step)).message },
            diagnostic = app.storeText { failure.feedback(it, it.getString(R.string.offline_operation), it.getString(step)).diagnostic }))
    }

    private fun revisionChanged(account: String, id: String, latest: DriveItem?) {
        when {
            latest == null -> finish(account, id, OfflineStatus.Missing)
            latest.canPinOffline() -> finish(account, id, OfflineStatus.Changed, latest.revision)
            else -> finish(account, id, OfflineStatus.Failed, detail = app.storeText { it.getString(R.string.offline_revision_unknown) })
        }
    }

    @Synchronized
    private fun request(account: String, id: String): OfflineEntry? =
        if (account == localAccount()) readEntries(account).firstOrNull { it.request == id } else null

    @Synchronized
    private fun finish(
        account: String, id: String, status: OfflineStatus, revision: String? = null,
        detail: String? = null, diagnostic: String? = null,
    ) {
        val entry = request(account, id) ?: return
        replace(account, readEntries(account), entry.copy(status = status, request = null, targetRevision = revision, detail = detail, diagnostic = diagnostic))
    }

    @Synchronized
    private fun createStage(size: Long): File {
        if (!staging.isDirectory && !staging.mkdirs()) throw OfflineSpaceException()
        val used = copies.walkTopDown().filter(File::isFile).sumOf(File::length)
        if (!offlineFits(size, used, staging.usableSpace)) throw OfflineSpaceException()
        return File.createTempFile("offline-", ".part", staging)
    }

    @Synchronized
    private fun commit(account: String, id: String, item: DriveItem, stage: File) {
        val entry = request(account, id) ?: return
        val copy = OfflineCopy(id, item.name, requireNotNull(item.revision), item.size)
        val target = file(copy)
        if (!target.parentFile!!.mkdirs() || !stage.renameTo(target)) {
            target.parentFile?.delete()
            throw UserFacingIOException(R.string.offline_save_failed)
        }
        try {
            replace(account, readEntries(account), entry.copy(name = item.name, copy = copy,
                status = OfflineStatus.Ready, request = null, targetRevision = null, detail = null))
        } catch (failure: Exception) {
            target.parentFile?.deleteRecursively()
            throw failure
        }
        entry.copy?.let(::removeCopy)
        scheduleChecks()
    }

    private fun enqueue(account: String, entries: List<OfflineEntry>, entry: OfflineEntry, revision: String?) {
        if (entry.request != null && entry.targetRevision == revision) {
            val existing = entries.firstOrNull { it.itemId == entry.itemId }
            if (existing?.location == entry.location) {
                schedule(account, entry.request)
                return
            }
        }
        val pending = queued(entry, revision)
        replace(account, entries, pending)
        entry.request?.let { WorkManager.getInstance(app).cancelUniqueWork(workName(it)) }
        schedule(account, requireNotNull(pending.request))
    }

    private fun queued(entry: OfflineEntry, revision: String?) =
        entry.copy(status = OfflineStatus.Queued, targetRevision = revision, request = UUID.randomUUID().toString(), detail = null, diagnostic = null)

    private fun replace(account: String, entries: List<OfflineEntry>, entry: OfflineEntry) {
        save(account, entries.filterNot { it.itemId == entry.itemId } + entry)
    }

    private fun schedule(account: String, id: String) {
        val work = OneTimeWorkRequestBuilder<OfflineFileWorker>()
            .setInputData(workDataOf(OfflineFileWorker.ACCOUNT to account, OfflineFileWorker.REQUEST to id))
            .setConstraints(network)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(workName(id), ExistingWorkPolicy.KEEP, work)
    }

    private fun workName(id: String) = "offline-$id"

    private fun scheduleChecks() {
        val work = PeriodicWorkRequestBuilder<OfflineCheckWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(24, TimeUnit.HOURS)
            .setConstraints(network)
            .build()
        WorkManager.getInstance(app).enqueueUniquePeriodicWork(CHECKS, ExistingPeriodicWorkPolicy.KEEP, work)
    }

    private fun cancelChecks() {
        WorkManager.getInstance(app).cancelUniqueWork(CHECKS)
    }

    private fun localAccount(): String? = try {
        app.backend.account.offlineAccountId()?.let(::digestKey)
    } catch (_: UnreadableSessionException) {
        null
    }

    private fun requireAccount() = localAccount() ?: throw UserFacingIOException(R.string.offline_sign_in)

    private fun readEntries(account: String): List<OfflineEntry> {
        val record = try {
            JSONObject(catalog.readFully().decodeToString())
        } catch (_: FileNotFoundException) {
            JSONObject()
        } catch (failure: JSONException) {
            throw IOException("Ungültiges Offline-Verzeichnis", failure)
        }
        val owner = record.optString("account")
        if (owner.isNotEmpty() && owner != account) {
            clear()
            return emptyList()
        }
        val entries = try {
            val items = record.optJSONArray("entries") ?: JSONArray()
            List(items.length()) { index -> items.getJSONObject(index).toEntry() }
        } catch (failure: Exception) {
            throw IOException("Ungültige Offline-Dateien", failure)
        }
        if (!initialized) {
            val referenced = entries.mapNotNull { it.copy?.key }.toSet()
            copies.listFiles().orEmpty().filterNot { it.name in referenced }.forEach(::removeDirectory)
            staging.listFiles().orEmpty().forEach { it.delete() }
            initialized = true
        }
        return entries
    }

    private fun save(account: String, entries: List<OfflineEntry>) {
        if (!root.isDirectory && !root.mkdirs()) throw UserFacingIOException(R.string.offline_folder_missing)
        val data = JSONObject().put("account", account).put("entries", JSONArray(entries.map(OfflineEntry::toJson)))
            .toString().encodeToByteArray()
        val stream = catalog.startWrite()
        try {
            stream.write(data)
            stream.fd.sync()
            catalog.finishWrite(stream)
        } catch (failure: Exception) {
            catalog.failWrite(stream)
            throw failure
        }
        if (!catalog.readFully().contentEquals(data)) throw UserFacingIOException(R.string.offline_catalog_write_failed)
        changes.value++
    }

    private fun file(copy: OfflineCopy) = copies.resolve(copy.key).resolve(safeDownloadFileName(copy.name))
    private fun validFile(copy: OfflineCopy) = file(copy).takeIf { it.isFile && it.length() == copy.size }
    private fun uri(file: File) = FileProvider.getUriForFile(app, authority, file)
    private fun removeCopy(copy: OfflineCopy) = removeDirectory(copies.resolve(copy.key))

    private fun removeDirectory(directory: File) {
        directory.listFiles().orEmpty().forEach {
            app.revokeUriPermission(uri(it), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        directory.deleteRecursively()
    }

    private companion object {
        const val MAX_ENTRIES = 128
        const val CHECKS = "offline-check"
        val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    }
}

internal class OfflineSpaceException : IOException("Das Offline-Limit von 1 GiB oder der freie Gerätespeicher ist erreicht.")

private fun OfflineEntry.toJson(): JSONObject = JSONObject()
    .put("item", itemId).put("name", name).put("status", status.name)
    .put("parent", location.parentId).put("path", location.path)
    .put("revision", targetRevision).put("request", request).put("detail", detail).put("diagnostic", diagnostic)
    .put("copy", copy?.let {
        JSONObject().put("key", it.key).put("name", it.name).put("revision", it.revision).put("size", it.size)
    })

private fun JSONObject.toEntry() = OfflineEntry(
    itemId = getString("item"),
    name = getString("name"),
    location = OfflineLocation(
        optString("parent").takeIf(String::isNotEmpty),
        optString("path").takeIf(String::isNotEmpty),
    ),
    status = OfflineStatus.valueOf(getString("status")),
    targetRevision = optString("revision").takeIf(String::isNotEmpty),
    request = optString("request").takeIf(String::isNotEmpty),
    detail = optString("detail").takeIf(String::isNotEmpty),
    diagnostic = optString("diagnostic").takeIf(String::isNotEmpty),
    copy = optJSONObject("copy")?.let {
        OfflineCopy(UUID.fromString(it.getString("key")).toString(), it.getString("name"), it.getString("revision"), it.getLong("size"))
    },
)
