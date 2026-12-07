package com.gcloud.saf

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.gcloud.GCloudApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SafUploadWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(KEY) ?: return@withContext Result.failure()
        when ((applicationContext as GCloudApplication).safWrites.perform(id, runAttemptCount)) {
            UploadOutcome.Finished -> Result.success()
            UploadOutcome.Retry -> Result.retry()
        }
    }

    companion object {
        internal const val KEY = "writeId"
    }
}
