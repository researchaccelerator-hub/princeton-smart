package com.screenlake.recorder.services

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/**
 * The zip and upload work, as a sign-out sees it. The sign-out has already set
 * [com.screenlake.data.repository.CaptureStateRepository.accountChanging], so no new export work
 * is queued and running workers stop at their next check.
 */
object ExportWork {

    private val ON_DEMAND_WORK = listOf(ZipFileWorker.ZIP_ON_DEMAND_WORK, UploadWorker.UPLOAD_ON_DEMAND_WORK)
    private val WORKER_TAGS = listOf(ZipFileWorker::class.java.name, UploadWorker::class.java.name)

    /**
     * Cancels the on-demand zip and upload runs still waiting, then returns once no zip or upload
     * worker is running. A running worker is not cancelled, so a zip or an upload is never cut
     * off halfway: it stops at its next check. The periodic jobs keep their schedule, and a run
     * that starts while the sign-out is in progress stops at once. The caller bounds the wait.
     */
    suspend fun cancelAndAwaitIdle(context: Context) {
        val workManager = WorkManager.getInstance(context)
        for (name in ON_DEMAND_WORK) {
            workManager.getWorkInfosForUniqueWorkFlow(name).first()
                .filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
                .forEach { workManager.cancelWorkById(it.id) }
        }
        val (zip, upload) = WORKER_TAGS.map { workManager.getWorkInfosByTagFlow(it) }
        combine(zip, upload) { zips, uploads -> zips + uploads }
            .first { infos -> infos.none { it.state == WorkInfo.State.RUNNING } }
    }
}
