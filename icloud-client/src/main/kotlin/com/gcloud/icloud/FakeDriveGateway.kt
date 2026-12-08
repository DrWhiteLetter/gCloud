package com.gcloud.icloud

import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class FakeDriveGateway(extraRootFiles: Map<String, ByteArray> = emptyMap()) : DriveGateway {
    override val supportsRevisionRanges = true
    private data class Entry(val item: DriveItem, val parent: String, val data: ByteArray? = null)
    private val mutex = Mutex()
    private val entries = linkedMapOf<String, Entry>()
    private val trash = mutableMapOf<String, Entry>()

    init {
        add(ROOT_ID, "Beispiel", null, "root-folder")
        add(ROOT_ID, "known.txt", "Hello gCloud\n".encodeToByteArray(), "known-file")
        extraRootFiles.forEach { (name, data) -> add(ROOT_ID, name, data.copyOf()) }
    }

    override suspend fun listFolder(folderId: String): List<DriveItem> = mutex.withLock { children(folderId) }
    override suspend fun findItem(itemId: String): DriveItem? = mutex.withLock { entries[itemId]?.item }

    override suspend fun download(
        itemId: String, destination: OutputStream, range: ByteRange?, progress: (TransferProgress) -> Unit,
    ) {
        val content = mutex.withLock { entries[itemId]?.data ?: throw NoSuchElementException(itemId) }
        require(range == null || range.endInclusive < content.size)
        val offset = range?.start?.toInt() ?: 0
        val length = range?.length?.toInt() ?: content.size
        destination.write(content, offset, length)
        progress(TransferProgress(length.toLong(), length.toLong()))
    }

    override suspend fun downloadRevision(
        item: DriveItem, destination: OutputStream, range: ByteRange, progress: (TransferProgress) -> Unit,
    ) {
        val content = mutex.withLock {
            val current = entries[item.id]
            if (current == null || current.item.revision != item.revision || item.revision == null ||
                current.item.size != item.size
            ) throw DriveConflict("Die Datei wurde geändert. Aktualisiere den Ordner und lade sie erneut.")
            current.data ?: throw DriveConflict("Der Eintrag ist keine Datei.")
        }
        require(range.endInclusive < content.size)
        val start = range.start.toInt()
        val end = range.endInclusive.toInt() + 1
        var offset = start
        while (offset < end) {
            val count = minOf(end - offset, 256 * 1024)
            destination.write(content, offset, count)
            offset += count
            progress(TransferProgress((offset - start).toLong(), range.length))
            if (offset < end) delay(50)
        }
    }

    override suspend fun createFolder(parentId: String, name: String) = mutex.withLock {
        requireDriveName(name)
        children(parentId).requireAvailableName(name)
        add(parentId, name, null)
        FolderCreation.Confirmed
    }

    override suspend fun uploadNew(
        parentId: String, name: String, source: File, type: String?,
        beforeCommit: (String) -> Unit, progress: (TransferProgress) -> Unit,
    ): String {
        requireDriveName(name)
        if (source.length() > 16L * 1024 * 1024) throw DriveConflict("Die Demo unterstützt Uploads bis 16 MiB.")
        val bytes = source.readBytes()
        val id = mutex.withLock {
            children(parentId).requireAvailableName(name)
            val newId = revision()
            beforeCommit(newId)
            add(parentId, name, bytes, newId)
            newId
        }
        progress(TransferProgress(bytes.size.toLong(), bytes.size.toLong()))
        return id
    }

    override suspend fun rename(parentId: String, item: DriveItem, name: String) = mutex.withLock {
        requireDriveName(name)
        val current = checked(parentId, item)
        children(parentId).requireAvailableName(name, item.id)
        entries[item.id] = current.copy(item = current.item.copy(name = name, revision = revision()))
    }

    override suspend fun move(parentId: String, item: DriveItem, targetPath: List<String>) = mutex.withLock {
        val current = checked(parentId, item)
        val target = targetPath.last()
        if (parentId == target) return@withLock
        if (item.id in targetPath || targetPath.first() != ROOT_ID ||
            targetPath.zipWithNext().any { (parent, child) -> entries[child]?.parent != parent }
        ) throw DriveConflict("Dieser Zielordner ist nicht verfügbar.")
        children(target).requireAvailableName(item.name)
        entries[item.id] = current.copy(parent = target, item = current.item.copy(revision = revision()))
    }

    override suspend fun trash(parentId: String, item: DriveItem) = mutex.withLock {
        checked(parentId, item)
        moveToTrash(item.id)
    }

    override suspend fun listTrash(): List<DriveItem> = mutex.withLock {
        trash.values.filter { it.parent !in trash }.map(Entry::item)
    }

    override suspend fun restoreFromTrash(item: DriveItem) = mutex.withLock {
        val entry = trash[item.id]?.takeIf { it.item.revision == item.revision }
            ?: throw DriveConflict("Der Eintrag liegt nicht mehr im Papierkorb.")
        if (entry.parent != ROOT_ID && entries[entry.parent]?.item?.isFolder != true) {
            throw DriveConflict("Der ursprüngliche Ordner ist nicht verfügbar.")
        }
        children(entry.parent).requireAvailableName(entry.item.name)
        val pending = ArrayDeque(listOf(item.id))
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            pending.addAll(trash.values.filter { it.parent == next }.map { it.item.id })
            trash.remove(next)?.let { original ->
                entries[next] = original.copy(item = original.item.copy(revision = revision()))
            }
        }
    }

    private fun add(parent: String, name: String, data: ByteArray?, id: String = revision()) {
        val item = DriveItem(id, name, data?.size?.toLong() ?: 0, data == null, Instant.now(), revision())
        entries[id] = Entry(item, parent, data)
    }

    private fun children(parent: String): List<DriveItem> {
        if (parent != ROOT_ID && entries[parent]?.item?.isFolder != true) throw NoSuchElementException(parent)
        return entries.values.filter { it.parent == parent }.map { it.item }
    }

    private fun checked(parent: String, item: DriveItem): Entry {
        val entry = entries[item.id]
        if (entry == null || entry.parent != parent || entry.item.revision != item.revision) {
            throw DriveConflict("Der Eintrag wurde geändert. Aktualisiere den Ordner.")
        }
        return entry
    }

    private fun moveToTrash(id: String) {
        val pending = ArrayDeque(listOf(id))
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            pending.addAll(entries.values.filter { it.parent == next }.map { it.item.id })
            entries.remove(next)?.let { trash[next] = it }
        }
    }

    private fun revision() = UUID.randomUUID().toString()
}
