package com.gcloud.saf

import com.gcloud.Folder

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.gcloud.GCloudApplication
import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.ProtocolFailure
import com.gcloud.icloud.ReauthenticationRequired
import com.gcloud.icloud.WebAccessRequired
import com.gcloud.icloud.driveNameError
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

internal class SafWrites(private val app: GCloudApplication) {
    private val journal = WriteJournal(app).also(WriteJournal::recover)
    private val directory = app.noBackupFilesDir.resolve("saf-writes")
    private val stage = WriteStage(directory, requireNotNull(app.getSystemService(StorageManager::class.java)))
    private val drive get() = app.backend.drive
    private val changes = MutableStateFlow(0)
    private val savedParents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val updates = changes.asStateFlow()
    val commits = savedParents.asSharedFlow()

    init {
        directory.listFiles().orEmpty().filter {
            it.extension == "stage" && journal.get(it.nameWithoutExtension)?.state.let { state ->
                state == null || state == WriteState.Done
            }
        }.forEach(stage::delete)
    }

    fun lookup(root: String, documentId: String): PendingWrite? =
        journal.get(documentId)?.takeIf { it.account == app.saf.index.account(root) && it.original == null }

    fun writable(root: String): Boolean = supported && app.saf.index.account(root) != UNKNOWN_ACCOUNT

    fun children(root: String, parent: String): List<PendingWrite> =
        journal.children(app.saf.index.account(root), parent).filter { it.original == null }

    suspend fun visible(): List<PendingWrite> = try {
        app.saf.read(null) { root -> journal.list(app.saf.index.account(root)).filter { it.original != null || it.state != WriteState.Draft } }
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: IOException) {
        emptyList()
    }

    suspend fun savedCopies(entries: List<PendingWrite>): Map<String, String> = app.saf.read(null) { root ->
        val account = app.saf.index.account(root)
        val parents = entries.filter { it.account == account && it.original != null && it.state == WriteState.Done }
            .map { it.parent }.distinct()
        val folders = mutableMapOf<String, List<DriveItem>>()
        val labels = mutableMapOf<String, String>()
        for (parent in parents) {
            val path = try {
                verifiedPath(root, parent, folders)
            } catch (_: IOException) {
                null
            }
            if (path != null) labels[parent] = path.joinToString(" / ", transform = Folder::name)
        }
        labels
    }

    suspend fun savedCopy(id: String): Pair<List<Folder>, DriveItem> = app.saf.read(null) { root ->
        val entry = journal.get(id)?.takeIf { it.account == app.saf.index.account(root) && it.state == WriteState.Done }
            ?: throw FileNotFoundException("Dieser Speicherauftrag gehört nicht zur aktuellen Sitzung.")
        val folders = mutableMapOf<String, List<DriveItem>>()
        val path = verifiedPath(root, entry.parent, folders)
        val item = drive.listFolder(entry.parent).singleOrNull { it.id == entry.remote && !it.isFolder }
            ?: throw FileNotFoundException("Die Kopie ist im bestätigten Zielordner nicht mehr verfügbar.")
        path to item
    }

    private suspend fun verifiedPath(
        root: String,
        parent: String,
        folders: MutableMap<String, List<DriveItem>>,
    ): List<Folder> {
        val ids = app.saf.index.folderPath(root, parent)
            ?: throw FileNotFoundException("Der bisherige Zielordner ist nicht mehr erreichbar.")
        return listOf(Folder(com.gcloud.icloud.ROOT_ID, "iCloud Drive")) + ids.zipWithNext().map { (ancestor, child) ->
            val item = folders.getOrPut(ancestor) { drive.listFolder(ancestor) }
                .singleOrNull { it.id == child && it.isFolder }
                ?: throw FileNotFoundException("Der bisherige Zielordner ist nicht mehr erreichbar.")
            Folder(item.id, item.name, item.manageable)
        }
    }

    @Synchronized
    fun create(root: String, parent: String, mime: String, displayName: String, existing: List<DriveItem>): String {
        if (!writable(root)) throw FileNotFoundException("Für dieses Gerät oder Konto ist kein bestätigter Schreibzugriff verfügbar.")
        driveNameError(displayName)?.let { throw FileNotFoundException(it) }
        val account = app.saf.index.account(root)
        val used = (existing.map(DriveItem::name) + journal.children(account, parent)
            .filter { it.state != WriteState.Done }.map(PendingWrite::name)).mapTo(hashSetOf(), ::nameKey)
        val name = if (nameKey(displayName) in used) {
            (2..9999).asSequence().map { suffixed(displayName, " ($it)") }.firstOrNull { nameKey(it) !in used }
                ?: throw FileNotFoundException("Der Dateiname ist bereits vergeben.")
        } else displayName
        return journal.create(account, parent, name, mime, null).also { changed(it) }.id
    }

    fun stagedFile(entry: PendingWrite): File? {
        if (entry.state !in setOf(WriteState.Ready, WriteState.Uploading, WriteState.Failed, WriteState.Uncertain)) return null
        return stage.file(entry.id).takeIf { it.isFile }
    }

    suspend fun open(
        root: String, parent: String, document: String, item: DriveItem?, mime: String,
        mode: String, refresh: suspend () -> DriveItem?,
    ): ParcelFileDescriptor {
        if (!writable(root) || mode !in setOf("w", "wt", "rw", "rwt")) {
            throw FileNotFoundException("gCloud unterstützt hier w, wt, rw und rwt.")
        }
        val new = lookup(root, document)?.takeUnless { it.state == WriteState.Done }
        val truncate = mode != "rw"
        val entry = new ?: run {
            val original = requireNotNull(item)
            val postfix = " (bearbeitet-${UUID.randomUUID().toString().take(8)})"
            journal.create(app.saf.index.account(root), parent, suffixed(original.name, postfix), mime, original.id)
        }
        val file = stage.file(entry.id)
        if (!journal.transition(entry.id, setOf(WriteState.Draft), WriteState.Writing)) {
            throw FileNotFoundException("Diese Datei ist gerade geöffnet oder wartet auf Bestätigung.")
        }
        changed(entry)
        try {
            if (item != null && new == null && !truncate) fillCopy(item, file, refresh)
            currentCoroutineContext().ensureActive()
            return stage.open(entry.id, file, mode.startsWith("rw"), truncate) { modified, size, error ->
                when {
                    error != null -> journal.transition(entry.id, WRITING, WriteState.Interrupted, size,
                        if (error is NoStageSpace) error.message else "Kein bestätigter Schreibabschluss.")
                    !modified && entry.original != null -> {
                        if (journal.get(entry.id)?.state == WriteState.Writing) remove(entry)
                    }
                    else -> if (journal.transition(entry.id, WRITING, WriteState.Ready, size)) enqueue(entry.id, delay = true)
                }
                changed(entry)
            }
        } catch (failure: Exception) {
            if (entry.original != null) remove(entry)
            else journal.transition(entry.id, WRITING, entry.state, entry.size)
            changed(entry)
            throw failure
        }
    }

    private suspend fun fillCopy(item: DriveItem, file: File, refresh: suspend () -> DriveItem?) {
        stage.truncate(file)
        stage.checkGrowth(file, item.size.coerceAtLeast(0))
        val job = currentCoroutineContext()
        var bytes = 0L
        file.outputStream().use { backing ->
            val output = object : OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    job.ensureActive()
                    stage.appendCopyBytes(file, bytes + length) { backing.write(buffer, offset, length) }
                    bytes += length
                }
            }
            drive.download(item.id, output)
        }
        if (item.size >= 0 && item.size != bytes || item.revision != null && refresh()?.revision != item.revision) {
            throw FileNotFoundException("Die Basisdatei wurde geändert. Öffne sie erneut.")
        }
    }

    fun endSession() {
        stage.closeAll().forEach { id ->
            journal.transition(id, WRITING, WriteState.Interrupted, detail = "Die gCloud-Sitzung wurde beendet.")
        }
        signal()
    }

    fun moved(account: String, item: String, destination: String) = journal.move(account, item, destination)

    fun schedulePending() {
        if (supported) journal.ready().forEach { enqueue(it.id) }
    }

    suspend fun retry(id: String) = app.saf.read(null) { root ->
        val entry = journal.get(id)?.takeIf { it.account == app.saf.index.account(root) } ?: return@read
        when (entry.state) {
            WriteState.Uncertain -> enqueue(id)
            WriteState.Failed -> if (journal.transition(id, setOf(WriteState.Failed), WriteState.Ready, clearRemote = true)) enqueue(id)
            WriteState.Ready -> enqueue(id)
            else -> Unit
        }
        changed(entry)
    }

    suspend fun discard(id: String) = app.saf.read(null) { root ->
        val entry = journal.get(id)?.takeIf { it.account == app.saf.index.account(root) } ?: return@read
        synchronized(this) {
            val current = journal.get(id)
            if (current?.state in setOf(WriteState.Draft, WriteState.Interrupted, WriteState.Failed, WriteState.Uncertain)) remove(entry)
        }
        changed(entry)
    }

    private fun remove(entry: PendingWrite) {
        journal.delete(entry.id)
        stage.delete(stage.file(entry.id))
    }

    suspend fun perform(id: String, attempt: Int): UploadOutcome {
        val entry = journal.get(id) ?: return UploadOutcome.Finished
        return try {
            app.saf.read(null) { root ->
                if (!writable(root) || entry.account != app.saf.index.account(root)) return@read UploadOutcome.Finished
                if (entry.state == WriteState.Uncertain) {
                    val confirmed = drive.listFolder(entry.parent).any { it.id == entry.remote && it.size == entry.size }
                    if (confirmed) done(entry, WriteState.Uncertain)
                    else recordWorkerIssue(entry, WriteState.Uncertain,
                        "Die reservierte Kopie ist im Zielordner noch nicht bestätigt. Gleiche erneut ab oder verwirf nur die lokale Kopie.")
                    return@read UploadOutcome.Finished
                }
                if (journal.get(id)?.state == WriteState.Writing) return@read UploadOutcome.Retry
                if (!journal.transition(id, setOf(WriteState.Ready), WriteState.Uploading)) return@read UploadOutcome.Finished
                upload(entry, attempt)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: FileNotFoundException) {
            recordWorkerIssue(entry, entry.state, "Melde dich in gCloud erneut an. Die lokale Kopie bleibt gespeichert.")
            UploadOutcome.Finished
        } catch (_: IOException) {
            if (attempt < 4) return UploadOutcome.Retry
            val uncertain = entry.state == WriteState.Uncertain
            recordWorkerIssue(entry, if (uncertain) WriteState.Uncertain else WriteState.Failed,
                if (uncertain) "Der iCloud-Status konnte nicht geprüft werden. Gleiche erneut ab."
                else "Der Upload konnte nicht gestartet werden. Versuche es erneut.")
            UploadOutcome.Finished
        }
    }

    private fun recordWorkerIssue(entry: PendingWrite, state: WriteState, detail: String) {
        if (entry.state in setOf(WriteState.Ready, WriteState.Uncertain) &&
            journal.transition(entry.id, setOf(entry.state), state, detail = detail)
        ) changed(entry)
    }

    private suspend fun upload(entry: PendingWrite, attempt: Int): UploadOutcome {
        changed(entry)
        try {
            val file = stage.file(entry.id)
            if (!file.isFile || file.length() != entry.size) throw DriveConflict("Die lokale Arbeitskopie fehlt oder ist unvollständig.")
            val job = currentCoroutineContext()
            val remote = drive.uploadNew(entry.parent, entry.name, file, entry.mime, beforeCommit = { id ->
                job.ensureActive()
                journal.reserve(entry.id, id)
            }) {}
            check(journal.get(entry.id)?.remote == remote)
            done(entry, WriteState.Uploading)
            return UploadOutcome.Finished
        } catch (failure: Exception) {
            val current = journal.get(entry.id)
            val reserved = current?.remote != null
            val state = when {
                failure is DriveConflict || failure is ProtocolFailure && !reserved -> WriteState.Failed
                reserved -> WriteState.Uncertain
                failure is ReauthenticationRequired || failure is WebAccessRequired || failure is CancellationException -> WriteState.Ready
                failure is IOException && attempt < 4 -> WriteState.Ready
                else -> WriteState.Failed
            }
            val message = when (state) {
                WriteState.Uncertain -> "Der Upload wird nicht automatisch wiederholt. Prüfe den Zielordner."
                WriteState.Failed -> if (failure is DriveConflict || failure is ProtocolFailure) failure.message else "Upload fehlgeschlagen."
                else -> null
            }
            journal.transition(entry.id, setOf(WriteState.Uploading), state, detail = message,
                clearRemote = state == WriteState.Failed)
            changed(entry)
            if (failure is CancellationException) throw failure
            return if (state == WriteState.Ready && failure !is ReauthenticationRequired && failure !is WebAccessRequired) {
                UploadOutcome.Retry
            } else UploadOutcome.Finished
        }
    }

    private fun done(entry: PendingWrite, from: WriteState) {
        if (journal.transition(entry.id, setOf(from), WriteState.Done)) {
            stage.delete(stage.file(entry.id))
            savedParents.tryEmit(entry.parent)
        }
        changed(entry)
    }

    private fun changed(entry: PendingWrite) {
        signal()
        app.saf.changed(entry.parent)
        app.saf.documentChanged(entry.id)
    }

    private fun signal() {
        synchronized(changes) { changes.value += 1 }
    }

    private fun enqueue(id: String, delay: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<SafUploadWorker>()
            .setInputData(workDataOf(SafUploadWorker.KEY to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .setInitialDelay(if (delay) 3 else 0, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork("saf-$id", ExistingWorkPolicy.KEEP, request)
    }

    private fun nameKey(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFC).lowercase(Locale.ROOT)

    private fun suffixed(name: String, suffix: String): String {
        val extension = name.lastIndexOf('.').takeIf { it > 0 && name.length - it <= 16 }?.let(name::substring).orEmpty()
        val stem = name.removeSuffix(extension)
        val budget = 255 - (suffix + extension).encodeToByteArray().size
        val shortened = StringBuilder()
        var bytes = 0
        for (codePoint in stem.codePoints().toArray()) {
            val next = String(Character.toChars(codePoint))
            val size = next.encodeToByteArray().size
            if (bytes + size > budget) break
            shortened.append(next)
            bytes += size
        }
        return shortened.toString() + suffix + extension
    }

    companion object {
        private val WRITING = setOf(WriteState.Writing)
        private val UNKNOWN_ACCOUNT = digestKey("icloud")
        val supported get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    }
}

internal enum class UploadOutcome { Finished, Retry }
