package com.screenlake.recorder.services

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.screenlake.data.database.entity.ScreenshotZipEntity
import com.screenlake.data.database.entity.UserEntity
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
import com.screenlake.recorder.constants.ConstantSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Uploads and zips go through one on-demand job each, so a run must not drop work: it retries
 * when another run holds the lock, uploads files that become ready while it is running, and
 * never fails (WorkManager would fail the run queued after it).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class UploadWorkerRunTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val repository: AccountRepository = mockk(relaxed = true)
    private val userRepository: UserRepository = mockk(relaxed = true)
    private val logRepository: LogRepository = mockk(relaxed = true)
    private val screenshotRepository: ScreenshotRepository = mockk(relaxed = true)
    private val zipRepository: ScreenshotZipRepository = mockk(relaxed = true)
    private val handler: UploadHandler = mockk()
    private val captureState = CaptureStateRepository()
    private val participantData = ParticipantDataGate()

    @Before
    fun setUp() {
        coEvery { userRepository.userExists() } returns true
        coEvery { userRepository.getUser() } returns UserEntity(email = "p@example.org")
        coEvery { handler.isNetworkConnected() } returns true
        coEvery { handler.prepareUploadSession() } returns UploadResult.SUCCESS
    }

    @After
    fun tearDown() {
        if (UploadWorker.mutex.isLocked) UploadWorker.mutex.unlock()
    }

    @Test
    fun `a run that finds another upload in progress retries instead of failing`() = runBlocking {
        UploadWorker.mutex.lock()

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
    }

    @Test
    fun `a zip that finishes during the run is uploaded by the same run`() = runBlocking {
        val first = zip(1)
        val second = zip(2)
        coEvery { zipRepository.getZipsToUpload() } returnsMany listOf(listOf(first), listOf(second), emptyList())
        coEvery { handler.uploadFile(any(), any(), any(), any(), any()) } returns UploadResult.SUCCESS

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { handler.uploadFile(File(first.file!!), 1, any(), any(), any()) }
        coVerify(exactly = 1) {
            handler.uploadFile(File(second.file!!), 2, any(), any(), any())
        } // Each pass reports its own progress; the last pass uploaded its only file.
        assertEquals(1.0, captureState.uploadProgress.value.uploadFractionComplete!!, 0.0)
    }

    @Test
    fun `a file that keeps failing is tried once per run`() = runBlocking {
        val stuck = zip(1)
        coEvery { zipRepository.getZipsToUpload() } returns listOf(stuck)
        coEvery { handler.uploadFile(any(), any(), any(), any(), any()) } returns UploadResult.CONFIGURATION_FAILURE

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { handler.uploadFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `repeated upload requests share one job`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        )

        OnDemandWork.requestNow(context, UploadWorker.UPLOAD_ON_DEMAND_WORK, UploadWorker::request)
        OnDemandWork.requestNow(context, UploadWorker.UPLOAD_ON_DEMAND_WORK, UploadWorker::request)

        val infos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(UploadWorker.UPLOAD_ON_DEMAND_WORK).get()
        assertEquals(1, infos.count { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun `a request queues one more run only when none is waiting`() {
        assertTrue(OnDemandWork.needsNewRun(emptyList()))
        assertTrue(OnDemandWork.needsNewRun(listOf(WorkInfo.State.RUNNING)))
        assertTrue(OnDemandWork.needsNewRun(listOf(WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED)))
        assertFalse(OnDemandWork.needsNewRun(listOf(WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED)))
        assertFalse(OnDemandWork.needsNewRun(listOf(WorkInfo.State.ENQUEUED)))
    }

    @Test
    fun `an AWS setup failure ends the run without failing a queued upload`() = runBlocking {
        coEvery { handler.prepareUploadSession() } returns UploadResult.CONFIGURATION_FAILURE

        assertEquals(ListenableWorker.Result.success(), worker().doWork())
    }

    @Test
    fun `a zip error ends the run without failing a queued zip`() = runBlocking {
        coEvery { screenshotRepository.getScreenshotCount() } throws IllegalStateException("broken row")

        assertEquals(ListenableWorker.Result.success(), zipWorker().doWork())
    }

    @Test
    fun `no zip is made while a sign-out is in progress`() = runBlocking {
        participantData.beginChange()

        assertEquals(ListenableWorker.Result.success(), zipWorker().doWork())

        // Nothing is read, so no CSV, zip or row is written.
        coVerify(exactly = 0) { screenshotRepository.getScreenshotCount() }
        coVerify(exactly = 0) { screenshotRepository.getPaginateScreenshotsById(any(), any(), any()) }
    }

    @Test
    fun `no upload runs while a sign-out is in progress`() = runBlocking {
        participantData.beginChange()

        assertEquals(ListenableWorker.Result.success(), worker().doWork())

        coVerify(exactly = 0) { handler.prepareUploadSession() }
        coVerify(exactly = 0) { handler.uploadFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an upload run stops between files when a sign-out starts`() = runBlocking {
        coEvery { zipRepository.getZipsToUpload() } returns listOf(zip(1), zip(2))
        coEvery { handler.uploadFile(any(), any(), any(), any(), any()) } answers {
            participantData.beginChange() // the sign-out starts during the first file
            UploadResult.SUCCESS
        }

        assertEquals(ListenableWorker.Result.success(), worker().doWork())

        // The first file finished; the second was not started.
        coVerify(exactly = 1) { handler.uploadFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a sign-out cancels waiting on-demand runs`() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        )
        // Waits for a network, so it stays queued.
        OnDemandWork.requestNow(context, UploadWorker.UPLOAD_ON_DEMAND_WORK, UploadWorker::request)

        ExportWork.cancelWaiting(context)

        val infos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(UploadWorker.UPLOAD_ON_DEMAND_WORK).get()
        assertEquals(listOf(WorkInfo.State.CANCELLED), infos.map { it.state })
    }

    @Test
    fun `a running zip or upload holds up a sign-out until it ends`() = runBlocking {
        var signOutWaited = false
        coEvery { zipRepository.getZipsToUpload() } returnsMany listOf(listOf(zip(1)), emptyList())
        coEvery { handler.uploadFile(any(), any(), any(), any(), any()) } coAnswers {
            // A sign-out starting during the upload has to wait for this run.
            participantData.beginChange()
            signOutWaited = participantData.writerCount.value == 1
            UploadResult.SUCCESS
        }

        worker().doWork()

        assertTrue(signOutWaited)
        // The run has ended, so the sign-out's wait for writers returns at once.
        assertEquals(0, participantData.writerCount.value)
    }

    @Test
    fun `a forced sign-out is not started while a manual one is in progress`() = runBlocking {
        every { repository.incrementCredentialFailureCount() } returns
            ConstantSettings.CREDENTIAL_FAILURE_NOTIFICATION_THRESHOLD
        coEvery { handler.prepareUploadSession() } answers {
            participantData.beginChange() // the participant signs out while this run prepares
            UploadResult.AUTHENTICATION_FAILURE
        }

        worker().doWork()

        coVerify(exactly = 0) { repository.forceSignOutForCredentialExpiry(any()) }
        coVerify { logRepository.saveLog("AUTH_RECOVERY_DEFERRED", "Busy") }
    }

    @Test
    fun `a manual sign-out asked for during a forced one is refused until it has finished`() = runBlocking {
        every { repository.incrementCredentialFailureCount() } returns
            ConstantSettings.CREDENTIAL_FAILURE_NOTIFICATION_THRESHOLD
        coEvery { handler.prepareUploadSession() } returns UploadResult.AUTHENTICATION_FAILURE
        val forcedSignOutHeld = kotlinx.coroutines.CompletableDeferred<Unit>()
        val forcedSignOutStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { repository.forceSignOutForCredentialExpiry(any()) } coAnswers {
            forcedSignOutStarted.complete(Unit)
            forcedSignOutHeld.await() // Amplify's sign-out has not answered yet
            true
        }

        val run = launch(kotlinx.coroutines.Dispatchers.Default) { worker().doWork() }
        forcedSignOutStarted.await()
        assertFalse("the manual sign-out is refused", participantData.beginChange())

        forcedSignOutHeld.complete(Unit)
        run.join()
        assertTrue("and can start once the forced one is done", participantData.beginChange())
    }

    @Test
    fun `a stopped upload run keeps the account change until the forced sign-out has answered`() = runBlocking {
        every { repository.incrementCredentialFailureCount() } returns
            ConstantSettings.CREDENTIAL_FAILURE_NOTIFICATION_THRESHOLD
        coEvery { handler.prepareUploadSession() } returns UploadResult.AUTHENTICATION_FAILURE
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { repository.forceSignOutForCredentialExpiry(any()) } coAnswers {
            started.complete(Unit)
            held.await()
            true
        }

        val run = launch(kotlinx.coroutines.Dispatchers.Default) { worker().doWork() }
        started.await()
        run.cancel() // WorkManager stops the worker while Amplify's sign-out is pending
        kotlinx.coroutines.delay(100)
        assertTrue("still changing while the sign-out is pending", participantData.changing.value)

        held.complete(Unit)
        run.join()
        assertFalse("ends once it has answered", participantData.changing.value)
    }

    @Test
    fun `a forced sign-out runs as an account change once the upload run has left`() = runBlocking {
        every { repository.incrementCredentialFailureCount() } returns
            ConstantSettings.CREDENTIAL_FAILURE_NOTIFICATION_THRESHOLD
        coEvery { handler.prepareUploadSession() } returns UploadResult.AUTHENTICATION_FAILURE
        var changingDuringForcedSignOut = false
        coEvery { repository.forceSignOutForCredentialExpiry(any()) } answers {
            changingDuringForcedSignOut = participantData.changing.value
            true
        }

        worker().doWork()

        coVerify(exactly = 1) { repository.forceSignOutForCredentialExpiry(any()) }
        assertTrue(changingDuringForcedSignOut)
        assertFalse(participantData.changing.value)
    }

    private fun zipWorker(): ZipFileWorker = TestListenableWorkerBuilder<ZipFileWorker>(context)
        .setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters
            ): ListenableWorker = ZipFileWorker(
                appContext,
                workerParameters,
                userRepository,
                zipRepository,
                screenshotRepository,
                logRepository,
                mockk<AccessibilityEventRepository>(relaxed = true),
                mockk<PackageEventRepository>(relaxed = true),
                mockk<SessionRepository>(relaxed = true),
                captureState,
                participantData
            )
        })
        .build()

    private fun zip(id: Int): ScreenshotZipEntity {
        val file = File(context.cacheDir, "zip_$id.zip").apply { writeText("data") }
        return ScreenshotZipEntity(file = file.path).also { it.id = id }
    }

    private fun worker(): UploadWorker = TestListenableWorkerBuilder<UploadWorker>(context)
        .setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters
            ): ListenableWorker = UploadWorker(
                appContext,
                workerParameters,
                handler,
                repository,
                userRepository,
                zipRepository,
                logRepository,
                captureState,
                participantData
            )
        })
        .build()
}
