package com.example.truecart.sync

import android.content.Context
import android.util.Log
import androidx.work.*
import com.example.truecart.data.TrueCartDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * WorkManager worker that uploads unsynced bills to Firestore.
 *
 * - Runs in the background, survives app restarts and network drops.
 * - Retries with exponential backoff (30s → 1m → 2m → …, capped at 1h).
 * - Only uploads if the user has consented (SyncPrefs.uploadEnabled).
 * - A bill is uploaded at most once: after success the Room row is marked synced=true.
 */
class BillUploadWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "TrueCart"
        const val WORK_NAME = "truecart_bill_upload"

        /**
         * Enqueues a one-time upload job. If a job is already queued/running,
         * the existing one is kept (KEEP policy) — no duplicate uploads.
         */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<BillUploadWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)

            Log.d(TAG, "BillUploadWorker enqueued")
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefs = SyncPrefs(applicationContext)

        // Respect user's consent toggle
        if (!prefs.uploadEnabled) {
            Log.d(TAG, "BillUploadWorker: upload disabled by user — skipping")
            return@withContext Result.success()
        }

        val db   = TrueCartDatabase.getDatabase(applicationContext)
        val dao  = db.observedBillDao()
        val repo = FirebaseRepository()

        // Ensure we're authenticated before anything else
        val authed = repo.ensureAnonymousAuth()
        if (!authed) {
            Log.w(TAG, "BillUploadWorker: auth failed — will retry")
            return@withContext Result.retry()
        }

        val unsynced = dao.getUnsynced()
        Log.d(TAG, "BillUploadWorker: ${unsynced.size} bill(s) to upload")

        if (unsynced.isEmpty()) return@withContext Result.success()

        var anyFailed = false
        for (bill in unsynced) {
            val ok = repo.uploadBill(bill)
            if (ok) {
                dao.markSynced(bill.id)
                Log.d(TAG, "BillUploadWorker: bill id=${bill.id} uploaded and marked synced")
            } else {
                Log.w(TAG, "BillUploadWorker: bill id=${bill.id} upload failed")
                anyFailed = true
            }
        }

        // If any upload failed, retry the whole job (idempotent — already-synced rows are skipped)
        if (anyFailed) Result.retry() else Result.success()
    }
}
