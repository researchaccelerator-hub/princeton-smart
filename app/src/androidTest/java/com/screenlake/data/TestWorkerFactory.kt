package com.screenlake.data

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import com.screenlake.data.repository.AccessibilityEventRepository
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.PackageEventRepository
import com.screenlake.data.repository.ParticipantDataGate
import com.screenlake.data.repository.ScreenshotRepository
import com.screenlake.data.repository.ScreenshotZipRepository
import com.screenlake.data.repository.SessionRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.services.UploadWorker
import com.screenlake.recorder.services.ZipFileWorker
import io.mockk.mockk

class TestWorkerFactory(
    private val userRepository: UserRepository,
    private val isNetworkConnected: Boolean = true,
    private val logRepository: LogRepository = mockk(relaxed = true),
    private val accessibilityEventRepository: AccessibilityEventRepository = mockk(relaxed = true),
    private val packageEventRepository: PackageEventRepository = mockk(relaxed = true),
    private val sessionRepository: SessionRepository = mockk(relaxed = true),
    private val screenshotRepository: ScreenshotRepository = mockk(relaxed = true),
    private val screenshotZipRepository: ScreenshotZipRepository = mockk(relaxed = true),
    private val accountRepository: AccountRepository = mockk(relaxed = true)
) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters
    ): ListenableWorker? = when (workerClassName) {
        ZipFileWorker::class.java.name ->
            ZipFileWorker(
                appContext,
                workerParameters,
                userRepository,
                screenshotZipRepository,
                screenshotRepository,
                logRepository,
                accessibilityEventRepository,
                packageEventRepository,
                sessionRepository,
                CaptureStateRepository(),
                ParticipantDataGate()
            )

        UploadWorker::class.java.name ->
            UploadWorker(
                appContext,
                workerParameters,
                uploadHandler = TestUploadHandler(screenshotZipRepository, isNetworkConnected),
                accountRepository,
                userRepository,
                screenshotZipRepository,
                logRepository,
                CaptureStateRepository(),
                ParticipantDataGate()
            )

        ExceptionThrowingUploadHandler::class.java.name ->
            UploadWorker(
                appContext,
                workerParameters,
                uploadHandler = ExceptionThrowingUploadHandler(),
                accountRepository,
                userRepository,
                screenshotZipRepository,
                logRepository,
                CaptureStateRepository(),
                ParticipantDataGate()
            )

        else -> null
    }
}
