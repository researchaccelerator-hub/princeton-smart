package com.screenlake.recorder.services

import android.app.job.JobParameters
import android.app.job.JobService
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.GeneralOperationsRepository
import com.screenlake.di.ApplicationScope
import com.screenlake.di.IoDispatcher
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

@AndroidEntryPoint
class MetricService : JobService() {

    @Inject
    lateinit var generalOperationsRepository: GeneralOperationsRepository

    @Inject
    lateinit var captureState: CaptureStateRepository

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private var user: UserEntity? = null
    private val tag = "MetricService"
    private var job: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        Timber.tag(tag).d("Job ${params?.jobId} has started.")

        // Launch the coroutine in the IO Dispatcher
        job = appScope.launch(ioDispatcher) {
            runMetricJob(params)
        }

        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        // Cancel the job if the job is stopped unexpectedly
        job?.cancel()
        Timber.tag(tag).d("Job ${params?.jobId} was stopped.")
        return false
    }

    /**
     * Runs the metric job in a coroutine. Saves log information and finishes the job.
     *
     * @param params The JobParameters passed to the job by the system.
     */
    private suspend fun runMetricJob(params: JobParameters?) {
        try {
            // Log metric details to genOp
            generalOperationsRepository.saveLog(
                "METRIC_SERVICE_RUN_RECORDING",
                captureState.isRunning.toString()
            )
        } catch (e: Exception) {
            Timber.tag(tag).e(e, "Error while running the metric job.")
        } finally {
            // Finish the job once the metric operation is completed
            jobFinished(params, false)
            Timber.tag(tag).d("Job ${params?.jobId} has finished.")
        }
    }
}
