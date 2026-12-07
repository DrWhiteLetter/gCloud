package com.gcloud

import android.app.Application
import com.gcloud.saf.SafAccess
import com.gcloud.saf.SafWrites
import com.gcloud.icloud.AccountSession
import com.gcloud.icloud.DriveGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class GCloudApplication : Application() {
    internal val sessionStore by lazy { KeystoreSessionStore(this, SESSION_SLOT) }
    internal val backend by lazy { createBackend(this) }
    internal val downloads by lazy { DownloadStore(this) }
    internal val offline by lazy { OfflineFiles(this) }
    internal val saf by lazy { SafAccess(this) }
    internal val safWrites by lazy { SafWrites(this) }

    override fun onCreate() {
        super.onCreate()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            if (SafWrites.supported) safWrites.schedulePending()
            offline.schedulePending()
        }
    }
}

internal data class Backend(val account: AccountSession, val drive: DriveGateway)
