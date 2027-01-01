package com.screenlake.recorder.services

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.flow.first

/** The zip and upload work, as a sign-out sees it. */
object ExportWork {

    private val ON_DEMAND_WORK = listOf(ZipFileWorker.ZIP_ON_DEMAND_WORK, UploadWorker.UPLOAD_ON_DEMAND_WORK)

    /**
     * Cancels the on-demand zip and upload runs still waiting, so none runs after the sign-out.
     * Returns the names of the work it cancelled, for [requeue].
     * A running worker is not cancelled, so a zip or an upload is never cut off halfway: it is a
     * writer of [com.screenlake.data.repository.ParticipantDataGate], which the sign-out waits for.
     */
    suspend fun cancelWaiting(context: Context): Set<String> {
        val workManager = WorkManager.getInstance(context)
        val cancelled = mutableSetOf<String>()
        for (name in ON_DEMAND_WORK) {
            workManager.getWorkInfosForUniqueWorkFlow(name).first()
                .filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
                .forEach {
                    workManager.cancelWorkById(it.id)
                    cancelled += name
                }
        }
        return cancelled
    }

    /**
     * Asks again for what [cancelWaiting] cancelled, for a sign-out that ended without signing
     * out. Call it once the account change has ended, or the runs are refused again.
     */
    fun requeue(context: Context, cancelled: Set<String>) {
        when {
            // The zip run queues the upload after it.
            ZipFileWorker.ZIP_ON_DEMAND_WORK in cancelled -> ZipFileWorker.enqueueThenUpload(context)

            UploadWorker.UPLOAD_ON_DEMAND_WORK in cancelled -> UploadWorker.enqueue(context)
        }
    }
}
