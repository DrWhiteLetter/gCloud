package com.gcloud.saf

import android.os.ParcelFileDescriptor
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ProxyFileDescriptorCallback
import android.os.StatFs
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import com.gcloud.R
import com.gcloud.UserFacingIOException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Bounds writes even while the client still holds its seekable descriptor. */
internal class WriteStage(private val directory: File, private val storage: StorageManager) {
    private val lock = Any()
    private val proxyHandler by lazy { handler("gCloud write I/O") }
    private val closeHandler by lazy { handler("gCloud write close") }
    private val handles = mutableMapOf<String, Writer>()
    private var usedBytes: Long? = null

    private fun usage(): Long = usedBytes ?: directory.listFiles().orEmpty().filter(File::isFile).sumOf(File::length)
        .also { usedBytes = it }

    private inline fun <T> accountForSize(file: File, action: () -> T): T {
        val used = usage()
        val before = file.length()
        return try {
            action()
        } finally {
            usedBytes = used + file.length() - before
        }
    }

    fun delete(file: File) = synchronized(lock) {
        accountForSize(file) { file.delete() }
    }

    fun truncate(file: File) = synchronized(lock) {
        accountForSize(file) { RandomAccessFile(file, "rw").use { it.setLength(0) } }
    }

    fun file(id: String): File {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw UserFacingIOException(R.string.write_stage_missing)
        return File(directory, "$id.stage")
    }

    fun open(id: String, file: File, readWrite: Boolean, truncate: Boolean, closed: (Boolean, Long, IOException?) -> Unit): ParcelFileDescriptor {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) throw UserFacingIOException(R.string.provider_write_unavailable)
        val writer = synchronized(lock) {
            if (handles.containsKey(id)) throw UserFacingIOException(R.string.provider_write_open)
            val backing = RandomAccessFile(file, "rw")
            try {
                if (truncate) accountForSize(file) { backing.setLength(0) }
                Writer(file, backing, truncate).also { handles[id] = it }
            } catch (failure: Exception) {
                backing.close()
                throw failure
            }
        }
        try {
            val mode = if (readWrite) ParcelFileDescriptor.MODE_READ_WRITE else ParcelFileDescriptor.MODE_WRITE_ONLY
            val fd = storage.openProxyFileDescriptor(mode, writer, proxyHandler)
            // Explicit Android close is distinct from process death or a detached native descriptor.
            return ParcelFileDescriptor.wrap(fd, closeHandler) { status ->
                val result = synchronized(lock) {
                    handles.remove(id, writer)
                    writer.finish(status)
                }
                closed(result.changed, result.size, result.error)
            }
        } catch (failure: Exception) {
            synchronized(lock) {
                handles.remove(id)
                writer.finish(UserFacingIOException(R.string.provider_write_open))
            }
            throw failure
        }
    }

    fun closeAll(): Set<String> = synchronized(lock) {
        handles.values.forEach { it.finish(UserFacingIOException(R.string.write_session_ended)) }
        handles.keys.toSet().also { handles.clear() }
    }

    fun appendCopyBytes(file: File, resultingSize: Long, write: () -> Unit) = synchronized(lock) {
        checkGrowth(file, resultingSize)
        accountForSize(file, write)
    }

    fun checkGrowth(file: File, size: Long) = synchronized(lock) {
        val growth = (size - file.length()).coerceAtLeast(0)
        val used = usage()
        if (size > FILE_LIMIT || used + growth > TOTAL_LIMIT ||
            growth > 0 && StatFs(directory.path).availableBytes - RESERVE < growth
        ) throw NoStageSpace()
    }

    private inner class Writer(
        private val path: File,
        private val file: RandomAccessFile,
        private var changed: Boolean,
    ) : ProxyFileDescriptorCallback() {
        private var closed = false
        private var error: IOException? = null

        override fun onGetSize(): Long = io { file.length() }

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int = io {
            file.seek(offset)
            file.read(data, 0, size).coerceAtLeast(0)
        }

        override fun onWrite(offset: Long, size: Int, data: ByteArray): Int = io {
            if (offset < 0 || size < 0 || offset > FILE_LIMIT - size) throw NoStageSpace()
            checkGrowth(path, offset + size)
            file.seek(offset)
            accountForSize(path) { file.write(data, 0, size) }
            changed = changed || size != 0
            size
        }

        override fun onFsync() = io { file.fd.sync() }

        // The FUSE release callback alone cannot distinguish close from process death.
        override fun onRelease() = Unit

        fun finish(status: IOException?): FinishedWrite {
            if (!closed) {
                closed = true
                error = error ?: status
                try {
                    if (error == null && changed) file.fd.sync()
                } catch (failure: IOException) {
                    error = failure
                } finally {
                    try {
                        file.close()
                    } catch (failure: IOException) {
                        if (error == null) error = failure
                    }
                }
            }
            return FinishedWrite(changed, path.length(), error)
        }

        private fun <T> io(action: () -> T): T = synchronized(lock) {
            if (closed) throw ErrnoException("gCloud", OsConstants.EBADF)
            try {
                action()
            } catch (failure: IOException) {
                error = failure
                throw ErrnoException("gCloud", if (failure is NoStageSpace) OsConstants.ENOSPC else OsConstants.EIO)
            }
        }
    }

    private data class FinishedWrite(val changed: Boolean, val size: Long, val error: IOException?)

    private fun handler(name: String): Handler =
        Handler(HandlerThread(name).apply { start() }.looper)

    companion object {
        const val FILE_LIMIT = 512L * 1024 * 1024
        private const val TOTAL_LIMIT = 1024L * 1024 * 1024
        private const val RESERVE = 32L * 1024 * 1024
    }
}

internal class NoStageSpace : IOException("Working copy storage limit reached")
