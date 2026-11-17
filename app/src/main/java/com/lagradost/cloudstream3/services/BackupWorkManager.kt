package com.lagradost.cloudstream3.services

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * Backups are manual only now.
 *
 * This worker is kept as a no-op so a periodic backup that an older version already
 * scheduled with WorkManager cannot fail or do anything unexpected after the update.
 * [com.lagradost.cloudstream3.CloudStreamApp] also cancels the unique work on start.
 */
class BackupWorkManager(context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result = Result.success()
}
