package com.gcloud

import android.provider.DocumentsContract
import com.gcloud.icloud.AccountSession
import com.gcloud.icloud.ByteRange
import com.gcloud.icloud.DownloadResume
import com.gcloud.icloud.DriveGateway
import com.gcloud.icloud.DriveConflict
import com.gcloud.icloud.DriveItem
import com.gcloud.icloud.FakeAccountSession
import com.gcloud.icloud.FakeDriveGateway
import com.gcloud.icloud.ROOT_ID
import com.gcloud.icloud.SessionState
import com.gcloud.icloud.TransferProgress
import com.gcloud.icloud.TrustedPhone
import com.gcloud.icloud.TwoFactorChallenge
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal const val SESSION_SLOT = "demo"
internal const val DEMO_SESSION = "demo-session-v1"

internal fun createBackend(app: GCloudApplication): Backend {
    val store = app.sessionStore
    val fake = FakeAccountSession(TwoFactorChallenge.Device(listOf(TrustedPhone("1", "•• 42"))))
    val rootsUri = DocumentsContract.buildRootsUri(ProbeDocumentsProvider.AUTHORITY)
    val account = object : AccountSession by fake {
        override fun cachedAccountId(): String? = "test-account".takeIf { store.load() == DEMO_SESSION }
        override fun offlineAccountId(): String? = cachedAccountId()

        override suspend fun verifyCode(code: CharArray): SessionState =
            fake.verifyCode(code).also {
                store.save(DEMO_SESSION)
                app.contentResolver.notifyChange(rootsUri, null)
            }

        override suspend fun restore(): SessionState =
            if (store.load() == DEMO_SESSION) SessionState.Restored("test-account")
            else SessionState.SignedOut

        override suspend fun logout() {
            store.clear()
            fake.logout()
            app.contentResolver.notifyChange(rootsUri, null)
        }
    }
    val fixtures = FakeDriveGateway(mapOf("Notizen.txt" to "Nur für die lokale gCloud-Demo.".encodeToByteArray()))
    val drive = object : DriveGateway by fixtures {
        override suspend fun listFolder(folderId: String): List<DriveItem> {
            delay(250)
            val children = fixtures.listFolder(folderId)
            return if (folderId == ROOT_ID) children + probeFiles else children
        }

        override suspend fun findItem(itemId: String): DriveItem? =
            probeFiles.firstOrNull { it.id == itemId } ?: fixtures.findItem(itemId)

        override suspend fun download(
            itemId: String,
            destination: OutputStream,
            range: ByteRange?,
            progress: (TransferProgress) -> Unit,
        ) {
            val probe = probeFiles.firstOrNull { it.id == itemId }
            if (probe != null) {
                if (probe.revision == null) delay(1500)
                writeProbe(probe, destination, range ?: ByteRange(0, probe.size - 1), progress)
            } else {
                // Keep the transfer active long enough to exercise cancellation in the demo.
                delay(4200)
                fixtures.download(itemId, destination, range, progress)
            }
        }

        override suspend fun downloadRevision(
            item: DriveItem,
            destination: OutputStream,
            range: ByteRange,
            progress: (TransferProgress) -> Unit,
        ) {
            val probe = probeFiles.firstOrNull { it.id == item.id }
            if (probe != null) {
                if (item.revision != probe.revision || probe.revision == null) throw DriveConflict("Revision fehlt.")
                writeProbe(probe, destination, range, progress)
            } else {
                if (item.size <= 256 * 1024) delay(4200)
                fixtures.downloadRevision(item, destination, range, progress)
            }
        }

        override suspend fun downloadResumable(
            item: DriveItem,
            parentId: String?,
            destination: OutputStream,
            resume: DownloadResume?,
            onValidator: (String) -> Unit,
            progress: (TransferProgress) -> Unit,
        ) = super<DriveGateway>.downloadResumable(item, parentId, destination, resume, onValidator, progress)
    }
    return Backend(account, drive)
}

private val probeFiles = listOf(
    DriveItem("saf-seek-probe", "MS3 Grossdatei.bin", 4L * 1024 * 1024 * 1024 + 1024 * 1024,
        false, revision = "ms3-seek-v1", manageable = false),
    DriveItem("saf-copy-probe", "MS3 Arbeitskopie.bin", 512 * 1024L, false, manageable = false),
)

private suspend fun writeProbe(
    item: DriveItem, output: OutputStream, range: ByteRange, progress: (TransferProgress) -> Unit,
) {
    require(range.endInclusive < item.size)
    val context = currentCoroutineContext()
    val buffer = ByteArray(64 * 1024)
    var offset = range.start
    progress(TransferProgress(0, range.length))
    while (offset <= range.endInclusive) {
        context.ensureActive()
        val count = minOf(buffer.size.toLong(), range.endInclusive - offset + 1).toInt()
        for (i in 0 until count) buffer[i] = ((offset + i) % 251).toByte()
        output.write(buffer, 0, count)
        offset += count
        progress(TransferProgress(offset - range.start, range.length))
    }
}
