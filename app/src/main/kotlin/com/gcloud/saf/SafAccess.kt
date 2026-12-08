package com.gcloud.saf

import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import com.gcloud.GCloudApplication
import com.gcloud.R
import com.gcloud.UnreadableSessionException
import com.gcloud.UserFacingFileNotFound
import com.gcloud.icloud.SessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class SafAccess(private val app: GCloudApplication) {
    val index = DocumentIndex(app)
    val cache = DocumentCache(app.cacheDir.resolve("saf"))
    val authority = "${app.packageName}.drive"
    private val lock = Any()
    private val accountChanges = Mutex()
    private val active = mutableMapOf<Job, () -> Unit>()
    private var changing = false

    fun localRoot(): String? = synchronized(lock) {
        if (changing) return null
        val available = try {
            app.sessionStore.load()?.takeUnless { it.contains("\"reauth\":true") } != null
        } catch (_: UnreadableSessionException) {
            false
        }
        if (available) index.root() else null
    }

    suspend fun <T> read(signal: CancellationSignal?, abort: () -> Unit = {}, action: suspend (String) -> T): T {
        val job = requireNotNull(currentCoroutineContext()[Job])
        val stop = {
            job.cancel()
            abort()
        }
        synchronized(lock) {
            if (changing) throw UserFacingFileNotFound(R.string.provider_session_changing)
            active[job] = stop
        }
        try {
            signal?.setOnCancelListener(stop)
            signal?.throwIfCanceled()
            val account = app.backend.account.restore() as? SessionState.Restored
                ?: throw UserFacingFileNotFound(R.string.provider_sign_in)
            val root = synchronized(lock) {
                job.ensureActive()
                index.bind(account.accountId)
            }
            return action(root)
        } catch (failure: CancellationException) {
            if (signal?.isCanceled == true) throw OperationCanceledException()
            throw failure
        } finally {
            signal?.setOnCancelListener(null)
            synchronized(lock) { active.remove(job) }
        }
    }

    suspend fun <T> changeAccount(action: suspend () -> T): T = accountChanges.withLock {
        val operations = synchronized(lock) {
            changing = true
            active.toMap()
        }
        try {
            withContext(NonCancellable) {
                operations.values.forEach { it() }
                operations.keys.joinAll()
                app.safWrites.endSession()
                app.revokeUriPermission(Uri.Builder().scheme("content").authority(authority).build(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                index.clear()
                cache.clear()
            }
            action()
        } finally {
            synchronized(lock) { changing = false }
            notifyRoots()
        }
    }

    fun notifyRoots() {
        runCatching { app.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority), null) }
    }

    fun changed(vararg parents: String) {
        runCatching {
            index.notificationIds(*parents).forEach { id ->
                app.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(authority, id), null)
                app.contentResolver.notifyChange(DocumentsContract.buildDocumentUri(authority, id), null)
            }
        }
    }

    fun moved(item: String, source: String, destination: String) {
        runCatching {
            index.move(item, destination)
            localRoot()?.let { app.safWrites.moved(index.account(it), item, destination) }
        }
        changed(source, destination, item)
    }

    fun documentChanged(id: String) {
        runCatching { app.contentResolver.notifyChange(DocumentsContract.buildDocumentUri(authority, id), null) }
    }
}
