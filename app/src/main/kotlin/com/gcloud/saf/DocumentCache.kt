package com.gcloud.saf

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.StatFs
import com.gcloud.icloud.DriveGateway
import com.gcloud.icloud.DriveItem
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Seekable private snapshots. Downloads write directly to disk with a fixed memory footprint. */
internal class DocumentCache(
    private val directory: File,
    private val freeBytes: (File) -> Long = { StatFs(it.path).availableBytes },
) {
    private val transfers = Mutex()
    private val leases = mutableMapOf<File, Int>()
    private var initialized = false

    suspend fun open(
        root: String, item: DriveItem, drive: DriveGateway, refresh: suspend () -> DriveItem?,
    ): ParcelFileDescriptor = transfers.withLock {
        initialize()
        val revision = item.revision?.takeIf { it.isNotBlank() }
        val cacheFile = revision?.let { File(directory, digestKey("$root\u0000${item.id}\u0000$it") + ".blob") }
        if (cacheFile?.isFile == true && (item.size < 0 || cacheFile.length() == item.size)) {
            return@withLock openFile(cacheFile, transient = false)
        }
        val limit = makeRoom(item.size)
        val stage = File.createTempFile("download-", ".part", directory)
        val job = currentCoroutineContext()
        try {
            var bytes = 0L
            stage.outputStream().use { file ->
                val output = object : OutputStream() {
                    override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

                    override fun write(buffer: ByteArray, offset: Int, length: Int) {
                        job.ensureActive()
                        if (length > limit - bytes) throw noSpace()
                        file.write(buffer, offset, length)
                        bytes += length
                    }
                }
                drive.download(item.id, output) { progress ->
                    if ((progress.total ?: 0) > limit) throw noSpace()
                }
            }
            if (item.size >= 0 && bytes != item.size) throw FileNotFoundException("Der Download ist unvollständig.")
            if (revision != null && refresh()?.revision != revision) {
                throw FileNotFoundException("Die Datei wurde während des Downloads geändert. Öffne sie erneut.")
            }
            job.ensureActive()
            if (stage.length() != bytes) throw FileNotFoundException("Die lokale Kopie ist unvollständig.")
            val snapshot = cacheFile ?: File(directory, stage.nameWithoutExtension + ".temporary")
            if (!stage.renameTo(snapshot)) throw FileNotFoundException("Die Datei konnte nicht zwischengespeichert werden.")
            try {
                openFile(snapshot, transient = cacheFile == null)
            } catch (failure: Exception) {
                if (cacheFile == null) snapshot.delete()
                throw failure
            }
        } finally {
            stage.delete()
        }
    }

    suspend fun clear() = transfers.withLock {
        directory.listFiles().orEmpty().forEach { it.delete() }
    }

    private fun initialize() {
        if (!directory.isDirectory && !directory.mkdirs()) throw noSpace()
        if (!initialized) {
            directory.listFiles().orEmpty().filter { it.extension != "blob" }.forEach { it.delete() }
            initialized = true
        }
    }

    private fun makeRoom(expected: Long): Long {
        if (expected > MAX_BYTES) throw noSpace()
        val entries = directory.listFiles().orEmpty().filter { it.isFile }
        var used = entries.sumOf { it.length() }
        fun available() = freeBytes(directory) - RESERVE_BYTES
        for (entry in entries.sortedBy { it.lastModified() }) {
            if (expected >= 0 && used <= MAX_BYTES - expected && available() >= expected) break
            if (synchronized(leases) { leases.containsKey(entry) }) continue
            val bytes = entry.length()
            if (entry.delete()) used -= bytes
        }
        val budget = minOf(MAX_BYTES - used, available())
        if (budget < expected.coerceAtLeast(0)) throw noSpace()
        return budget
    }

    private fun openFile(file: File, transient: Boolean): ParcelFileDescriptor {
        synchronized(leases) { leases[file] = (leases[file] ?: 0) + 1 }
        file.setLastModified(System.currentTimeMillis())
        try {
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY, closeHandler) {
                release(file, transient)
            }
        } catch (failure: Exception) {
            release(file, transient)
            throw failure
        }
    }

    private fun release(file: File, transient: Boolean) {
        synchronized(leases) {
            val remaining = (leases[file] ?: 1) - 1
            if (remaining == 0) {
                leases.remove(file)
                if (transient) file.delete()
            } else {
                leases[file] = remaining
            }
        }
    }

    private fun noSpace() = FileNotFoundException("Zu wenig Speicher für den Direktzugriff auf diese Datei.")

    private companion object {
        const val MAX_BYTES = 8L * 1024 * 1024 * 1024
        const val RESERVE_BYTES = 64L * 1024 * 1024
        val closeHandler by lazy { Handler(Looper.getMainLooper()) }
    }
}
