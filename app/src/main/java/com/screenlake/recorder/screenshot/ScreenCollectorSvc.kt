package com.screenlake.recorder.screenshot

import android.content.Context
import android.os.Binder
import com.screenlake.data.database.dao.ScreenshotDao
import com.screenlake.data.database.entity.ScreenshotEntity
import com.screenlake.data.enums.MobIleStatusEnum
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.GeneralOperationsRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.di.ApplicationScope
import com.screenlake.di.IoDispatcher
import com.screenlake.recorder.authentication.AuthRecoveryManager
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.constants.ConstantSettings.IS_CONNECTED
import com.screenlake.recorder.constants.ConstantSettings.IS_POWERED
import com.screenlake.recorder.constants.ConstantSettings.IS_RECORDING
import com.screenlake.recorder.constants.ConstantSettings.OCR_DONE
import com.screenlake.recorder.constants.ConstantSettings.OCR_NOT
import com.screenlake.recorder.constants.ConstantSettings.SCREENSHOT_MAPPING
import com.screenlake.recorder.services.ScreenshotService
import com.screenlake.recorder.utilities.HardwareChecks
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

@Singleton
class ScreenCollectorSvc @Inject constructor(
    private val context: Context,
    private val amplifyRepository: AmplifyRepository,
    private val screenshotDao: ScreenshotDao,
    private val generalOperationsRepository: GeneralOperationsRepository,
    private val logRepository: LogRepository,
    private val screenCollector: ScreenCollector,
    private val authRecoveryManager: AuthRecoveryManager,
    private val captureState: CaptureStateRepository
) {

    @Inject
    lateinit var cloudAuthentication: CloudAuthentication

    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private val nextIncrement =
        captureState.settings.value.screenshotInterval ?: SCREENSHOT_MAPPING[ScreenshotService.framesPerSecondConst]!!
    private var uploadCounter = 0L
    private var zipCounter = 0L
    private var metricCounter = 0L
    private var credentialCounter = 0L
    private var wifiFirstSession = false
    private var firstUpload = false
    private var isUploadingDuration = 0L
    private var isZippingDuration = 0L
    private val workCoordinatorLimit = 30000L

    companion object {
        private const val TAG_SCREEN_COLLECTOR_SVC = "ScreenCollectorSvc"
    }

    /**
     * Adds a screenshot to the screen collector.
     *
     * @param screenshot The screenshot to be added.
     */
    suspend fun add(screenshot: ScreenshotEntity) {
        screenCollector.add(screenshot)
    }

    /**
     * Coordinates various work tasks such as uploading and zipping screenshots.
     */
    suspend fun workCoordinator() {
        uploadCounter += workCoordinatorLimit
        zipCounter += workCoordinatorLimit

        val uploadInterval = 60000L
        if (isSettingsResolved()) {
            if (!wifiFirstSession) {
                uploadCounter = uploadInterval
                wifiFirstSession = true
            }
        } else {
            wifiFirstSession = false
        }

        val zipInterval = 60000L
        Timber.tag(
            TAG_SCREEN_COLLECTOR_SVC
        ).d(
            "SummaryOfCounters => uploadCounter:$uploadCounter, zipCounter:$zipCounter, zipInterval:$zipInterval uploadInterval:$uploadInterval"
        )

        checkUploadZipFiles(uploadInterval)
        checkScreenshotsToZip(zipInterval)
        triggerMetrics()
        checkCredentials()
    }

    /**
     * Gets the count of screenshots where OCR is complete.
     *
     * @return The count of screenshots with completed OCR.
     */
    private suspend fun getOCRScreenshotCount() {
        screenshotDao.getOcrCompleteOrRestrictedCount()
    }

    /**
     * Checks and zips screenshots if the zip counter exceeds the zip interval.
     *
     * @param zipInterval The interval at which screenshots should be zipped.
     */
    private suspend fun checkScreenshotsToZip(zipInterval: Long) {
        if (zipCounter >= zipInterval) {
            isZippingDuration = 0L
            Timber.tag(
                TAG_SCREEN_COLLECTOR_SVC
            ).d(
                "About to zip screenshots => zipCounter:$zipCounter, (zipCounter >= zipInterval):${zipCounter >= zipInterval}"
            )
            withContext(Dispatchers.IO) { screenCollector.zipUpScreenShots(0, 5000) }
            zipCounter = 0L
        }
    }

    /**
     * Triggers the emission of metrics at specified intervals.
     */
    private suspend fun triggerMetrics() {
        if (metricCounter >= ConstantSettings.getMetricInterval()) {
            Timber.tag("Metrics").d("Emmitting metrics.")
            System.gc()

            logRepository.saveLog(IS_RECORDING, captureState.isRunning.toString())
            logRepository.saveLog(IS_CONNECTED, HardwareChecks.isConnected(context).toString())
            logRepository.saveLog(IS_POWERED, HardwareChecks.isPowerConnected(context).toString())
            logRepository.saveLog(OCR_NOT, getOCRScreenshotCount().toString())
            logRepository.saveLog(OCR_DONE, generalOperationsRepository.getScreenshotCount().toString())

            val status = amplifyRepository.getMobileStatus(context)
            val statusEnum = MobIleStatusEnum.TERMINATED.toString()
            if (status?.mobileStatus == statusEnum) {
                captureState.postRunning(false)
                amplifyRepository.confirmMobileStatusChange(status.id)
            }

            Binder.flushPendingCommands()
            metricCounter = 0L
        } else {
            metricCounter += workCoordinatorLimit
        }
    }

    /**
     * Checks and refreshes credentials at specified intervals.
     */
    private fun checkCredentials() {
        if (credentialCounter >= ConstantSettings.getCredentialInterval()) {
            cloudAuthentication.fetchCurrentAuthSession(onBadSession = {
                appScope.launch(ioDispatcher) {
                    authRecoveryManager.attemptSilentReauth(context)
                }
            })
            credentialCounter = 0L
        } else {
            credentialCounter += nextIncrement
        }
    }

    /**
     * Checks and uploads zip files if the upload counter exceeds the upload interval.
     *
     * @param uploadInterval The interval at which zip files should be uploaded.
     */
    private suspend fun checkUploadZipFiles(uploadInterval: Long) {
        if (isSettingsResolved() && uploadCounter >= uploadInterval) {
            uploadCounter = 0L
            firstUpload = false
            isUploadingDuration = 0L
            Timber.tag(
                TAG_SCREEN_COLLECTOR_SVC
            ).d("About to upload zipFiles => (uploadCounter >= uploadInterval):${uploadCounter >= uploadInterval}")
            screenCollector.uploadZipFilesAsync(wifiFirstSession)
        }
    }

    /**
     * Checks if the settings are resolved for uploading or zipping.
     *
     * @return True if the settings are resolved, false otherwise.
     */
    private fun isSettingsResolved(): Boolean = when {
        captureState.settings.value.uploadOverPower == true -> HardwareChecks.isPowerConnected(
            this@ScreenCollectorSvc.context
        )

        captureState.settings.value.uploadOverWifi == true -> HardwareChecks.isConnected(
            this@ScreenCollectorSvc.context
        )

        else -> true
    }
}
