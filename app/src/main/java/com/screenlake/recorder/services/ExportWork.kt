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
     * A running worker is not cancelled, so a zip or an upload is never cut off halfway: it is a
     * writer of [com.screenlake.data.repository.ParticipantDataGate], which the sign-out waits for.
     */
    suspend fun cancelWaiting(context: Context) {
        val workManager = WorkManager.getInstance(context)
        for (name in ON_DEMAND_WORK) {
            workManager.getWorkInfosForUniqueWorkFlow(name).first()
                .filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
                .forEach { workManager.cancelWorkById(it.id) }
        }
    }
}
