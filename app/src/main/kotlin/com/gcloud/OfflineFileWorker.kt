package com.gcloud

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class OfflineFileWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val account = inputData.getString(ACCOUNT) ?: return@withContext Result.failure()
        val request = inputData.getString(REQUEST) ?: return@withContext Result.failure()
        try {
            val retry = (applicationContext as GCloudApplication).offline.perform(account, request, runAttemptCount)
            if (retry) Result.retry() else Result.success()
        } catch (_: IOException) {
            Result.failure()
        }
    }

    internal companion object {
        const val ACCOUNT = "account"
        const val REQUEST = "request"
    }
}

class OfflineCheckWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            (applicationContext as GCloudApplication).offline.checkAll(onlyReady = true)
            Result.success()
        } catch (_: IOException) {
            Result.failure()
        }
    }
}
