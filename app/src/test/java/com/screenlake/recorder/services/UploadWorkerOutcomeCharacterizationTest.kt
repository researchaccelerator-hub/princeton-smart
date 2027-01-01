package com.screenlake.recorder.services

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.screenlake.data.database.entity.ScreenshotZipEntity
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.ParticipantDataGate
import com.screenlake.data.repository.ScreenshotZipRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.viewmodels.WorkerProgressManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import java.io.File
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
 * What UploadWorker returns for each outcome of a run, and what it leaves behind locally.
 * UploadWorkerRunTest covers the lock and the on-demand job; this covers the result mapping.
 *
 * The worker never returns Result.failure. A run that cannot finish returns retry (files kept),
 * and a run that cannot ever succeed returns success so a queued upload is not failed with it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class UploadWorkerOutcomeCharacterizationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val repository: AccountRepository = mockk(relaxed = true) {
        coEvery { forceSignOutForCredentialExpiry(any()) } returns true
    }
    private val userRepository: UserRepository = mockk(relaxed = true)
    private val logRepository: LogRepository = mockk(relaxed = true)
    private val zipRepository: ScreenshotZipRepository = mockk(relaxed = true)
    private val handler: UploadHandler = mockk()

    // Written out, not read from ConstantSettings, so a change to the sign-out threshold
    // fails these tests.
    private val threshold = 6

    private var savedIsRunning = false
    private val created = mutableListOf<File>()

    @Before
    fun setUp() {
        savedIsRunning = UploadWorker.isRunning
        UploadWorker.isRunning = false
        WorkerProgressManager.clear()
        coEvery { userRepository.userExists() } returns true
        coEvery { userRepository.getUser() } returns UserEntity(email = "p@example.org")
        coEvery { zipRepository.getZipsToUpload() } returns emptyList()
        every { repository.incrementCredentialFailureCount() } returns 1
        coEvery { handler.isNetworkConnected() } returns true
        coEvery { handler.prepareUploadSession() } returns UploadResult.SUCCESS
        coEvery { handler.uploadFile(any(), any(), any(), any(), any()) } returns UploadResult.SUCCESS
        AuthRecoveryCoordinator.onLoginSucceeded(context)
    }

    @After
    fun tearDown() {
        if (UploadWorker.mutex.isLocked) UploadWorker.mutex.unlock()
        UploadWorker.isRunning = savedIsRunning
        AuthRecoveryCoordinator.onLoginSucceeded(context)
        created.forEach { it.delete() }
    }

    // ---- runs that do not upload ----

    @Test
    fun `an empty queue succeeds without any upload and reports zero counts`() = runBlocking {
        val result = worker().doWork()

        assertEquals(Result.success(), result)
        coVerify(exactly = 0) { handler.uploadFile(any(), any(), any(), any(), any()) }
        assertTrue(progress().contains("Upload has finished"))
    }

    @Test
    fun `without a registered user the run succeeds and never touches the network`() = runBlocking {
        coEvery { userRepository.userExists() } returns false
        coEvery { zipRepository.getZipsToUpload() } returns listOf(zip(1))

        assertEquals(Result.success(), worker().doWork())

        coVerify(exactly = 0) { handler.isNetworkConnected() }
        coVerify(exactly = 0) { handler.prepareUploadSession() }
        coVerify(exactly = 0) { handler.uploadFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `while sign-in recovery is pending the run succeeds and uploads nothing`() = runBlocking {
        context.getSharedPreferences("auth_recovery", Context.MODE_PRIVATE)
            .edit().putBoolean("auth_recovery_pending", true).commit()
        coEvery { zipRepository.getZipsToUpload() } returns listOf(zip(1))

        assertEquals(Result.success(), worker().doWork())

        coVerify(exactly = 0) { handler.prepareUploadSession() }
        coVerify(exactly = 0) { handler.uploadFile(any(), any(), any(), any(), any()) }
        assertTrue(progress().contains("Upload paused: sign in again to resume"))
    }

    @Test
    fun `offline at the start retries without preparing credentials`() = runBlocking {
        coEvery { handler.isNetworkConnected() } returns false
        coEvery { zipRepository.getZipsToUpload() } returns listOf(zip(1))

        assertEquals(Result.retry(), worker().doWork())

        coVerify(exactly = 0) { handler.prepareUploadSession() }
        coVerify(exactly = 0) { handler.uploadFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a stale running flag retries and logs instead of uploading`() = runBlocking {
        UploadWorker.isRunning = true

        assertEquals(Result.retry(), worker().doWork())

        coVerify { logRepository.saveLog("uploadZipFilesAsync", "uploadZipFilesAsync already running.") }
        coVerify(exactly = 0) { handler.prepareUploadSession() }
        // NOTE: the finally block clears the flag even though this run did not set it, so a
        // second worker is not blocked by the stale value.
        assertFalse(UploadWorker.isRunning)
    }

    // ---- credential preparation ----

    @Test
    fun `transient credential trouble retries and uploads nothing`() = runBlocking {
        coEvery { handler.prepareUploadSession() } returns UploadResult.TRANSIENT_FAILURE
        coEvery { zipRepository.getZipsToUpload() } returns listOf(zip(1))

        assertEquals(Result.retry(), worker().doWork())

        coVerify(exactly = 0) { handler.uploadFile(any(), any(), any(), any(), any()) }
        assertTrue(progress().contains("credentials are temporarily unavailable"))
    }

    @Test
    fun `credentials that cannot be renewed retry below the threshold and keep the user signed in`() = runBlocking {
        coEvery { handler.prepareUploadSession() } returns UploadResult.AUTHENTICATION_FAILURE
        every { repository.incrementCredentialFailureCount() } returns threshold - 1

        assertEquals(Result.retry(), worker().doWork())

        assertFalse(AuthRecoveryCoordinator.isPending(context))
        coVerify(exactly = 0) { repository.forceSignOutForCredentialExpiry(any()) }
        coVerify {
            logRepository.saveLog(
                ConstantSettings.UPLOAD_CREDENTIAL_FAILURE,
                "reason=upload_session_credentials;consecutiveFailures=${threshold - 1}"
            )
        }
    }

    @Test
    fun `credentials that cannot be renewed at the threshold start recovery and end with success`() = runBlocking {
        coEvery { handler.prepareUploadSession() } returns UploadResult.AUTHENTICATION_FAILURE
        every { repository.incrementCredentialFailureCount() } returns threshold

        assertEquals(Result.success(), worker().doWork())

        assertTrue(AuthRecoveryCoordinator.isPending(context))
        coVerify(exactly = 1) { repository.forceSignOutForCredentialExpiry(any()) }
        coVerify(exactly = 0) { handler.uploadFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a recovery decided under one account is skipped if another has signed in since`() = runBlocking {
        coEvery { handler.prepareUploadSession() } returns UploadResult.AUTHENTICATION_FAILURE
        every { repository.incrementCredentialFailureCount() } returns threshold
        val gate = spyk(ParticipantDataGate())
        // A login completes right after the run decides on recovery, before the recovery starts.
        every { gate.generation() } answers {
            val decidedUnder = callOriginal()
            gate.beginChange()
            gate.endChange()
            decidedUnder
        }

        assertEquals(Result.success(), worker(gate).doWork())

        coVerify(exactly = 0) { repository.forceSignOutForCredentialExpiry(any()) }
        assertFalse(AuthRecoveryCoordinator.isPending(context))
        coVerify { logRepository.saveLog("AUTH_RECOVERY_STALE", "upload_session_credentials") }
    }

    // ---- per-file outcomes ----

    @Test
    fun `a transient failure stops the run, keeps the rest and retries`() = runBlocking {
        val first = zip(1)
        val second = zip(2)
        val third = zip(3)
        coEvery { zipRepository.getZipsToUpload() } returns listOf(first, second, third)
        coEvery { handler.uploadFile(File(first.file!!), 1, any(), any(), any()) } returns UploadResult.SUCCESS
        coEvery { handler.uploadFile(File(second.file!!), 2, any(), any(), any()) } returns
            UploadResult.TRANSIENT_FAILURE

        assertEquals(Result.retry(), worker().doWork())

        coVerify(exactly = 1) { handler.uploadFile(File(first.file!!), 1, any(), any(), any()) }
        coVerify(exactly = 1) { handler.uploadFile(File(second.file!!), 2, any(), any(), any()) }
        coVerify(exactly = 0) { handler.uploadFile(File(third.file!!), 3, any(), any(), any()) }
        assertTrue(progress().contains("Upload paused after 1 file(s); the rest will retry."))
        // The worker never deletes an uploaded or failed file itself; the handler does.
        assertTrue(File(second.file!!).exists() && File(third.file!!).exists())
        coVerify(exactly = 0) { zipRepository.deleteScreenshotZip(any()) }
    }

    @Test
    fun `an authentication failure on a file stops the run and counts once below the threshold`() = runBlocking {
        val first = zip(1)
        val second = zip(2)
        coEvery { zipRepository.getZipsToUpload() } returns listOf(first, second)
        coEvery { handler.uploadFile(File(first.file!!), any(), any(), any(), any()) } returns
            UploadResult.AUTHENTICATION_FAILURE
        every { repository.incrementCredentialFailureCount() } returns 1

        assertEquals(Result.retry(), worker().doWork())

        coVerify(exactly = 1) { handler.uploadFile(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { repository.incrementCredentialFailureCount() }
        coVerify {
            logRepository.saveLog(
                ConstantSettings.UPLOAD_CREDENTIAL_FAILURE,
                "reason=upload_rejected;consecutiveFailures=1"
            )
        }
        assertTrue(progress().contains("Upload failed -> credentials expired. Will retry."))
    }

    @Test
    fun `an authentication failure on a file at the threshold starts recovery and succeeds`() = runBlocking {
        coEvery { zipRepository.getZipsToUpload() } returns listOf(zip(1))
        coEvery { handler.uploadFile(any(), any(), any(), any(), any()) } returns UploadResult.AUTHENTICATION_FAILURE
        every { repository.incrementCredentialFailureCount() } returns threshold

        assertEquals(Result.success(), worker().doWork())

        assertTrue(AuthRecoveryCoordinator.isPending(context))
        coVerify(exactly = 1) { repository.forceSignOutForCredentialExpiry(any()) }
    }

    @Test
    fun `a file that needs configuration is counted failed and the next file is still tried`() = runBlocking {
        val first = zip(1)
        val second = zip(2)
        coEvery { zipRepository.getZipsToUpload() } returns listOf(first, second)
        coEvery { handler.uploadFile(File(first.file!!), any(), any(), any(), any()) } returns
            UploadResult.CONFIGURATION_FAILURE

        assertEquals(Result.success(), worker().doWork())

        coVerify(exactly = 1) { handler.uploadFile(File(second.file!!), 2, any(), any(), any()) }
        assertTrue(progress().contains("Uploaded 1, failed 1, skipped 0."))
    }

    @Test
    fun `losing the network between files retries and leaves the next file untried`() = runBlocking {
        val first = zip(1)
        val second = zip(2)
        coEvery { zipRepository.getZipsToUpload() } returns listOf(first, second)
        // Start of run, before file one, then gone before file two.
        coEvery { handler.isNetworkConnected() } returnsMany listOf(true, true, false)

        assertEquals(Result.retry(), worker().doWork())

        coVerify(exactly = 1) { handler.uploadFile(File(first.file!!), 1, any(), any(), any()) }
        coVerify(exactly = 0) { handler.uploadFile(File(second.file!!), 2, any(), any(), any()) }
    }

    @Test
    fun `a record whose file is gone is deleted and counted skipped`() = runBlocking {
        val missing = ScreenshotZipEntity(file = File(context.cacheDir, "gone.zip").path).also { it.id = 7 }
        coEvery { zipRepository.getZipsToUpload() } returns listOf(missing)

        assertEquals(Result.success(), worker().doWork())

        coVerify(exactly = 1) { zipRepository.deleteScreenshotZip(missing) }
        coVerify(exactly = 0) { handler.uploadFile(any(), any(), any(), any(), any()) }
        assertTrue(progress().contains("Uploaded 0, failed 0, skipped 1."))
    }

    @Test
    fun `a missing file without a database id is skipped and nothing is deleted`() = runBlocking {
        val missing = ScreenshotZipEntity(file = File(context.cacheDir, "gone2.zip").path)
        coEvery { zipRepository.getZipsToUpload() } returns listOf(missing)

        assertEquals(Result.success(), worker().doWork())

        coVerify(exactly = 0) { zipRepository.deleteScreenshotZip(any()) }
        assertTrue(progress().contains("skipped 1."))
    }

    @Test
    fun `a record with no file path is skipped and kept`() = runBlocking {
        val noPath = ScreenshotZipEntity(file = null).also { it.id = 9 }
        coEvery { zipRepository.getZipsToUpload() } returns listOf(noPath)

        assertEquals(Result.success(), worker().doWork())

        coVerify(exactly = 0) { zipRepository.deleteScreenshotZip(any()) }
        coVerify(exactly = 0) { handler.uploadFile(any(), any(), any(), any(), any()) }
        assertTrue(progress().contains("skipped 1."))
    }

    @Test
    fun `more than 100 successful uploads in one run retries for the rest`() = runBlocking {
        val zips = (1..101).map { zip(it) }
        coEvery { zipRepository.getZipsToUpload() } returns zips

        assertEquals(Result.retry(), worker().doWork())

        coVerify(exactly = 100) { handler.uploadFile(any(), any(), any(), any(), any()) }
        assertTrue(progress().contains("Uploaded 100 file(s); 1 more will upload in the next run."))
    }

    @Test
    fun `exactly 100 uploads finish the run with success`() = runBlocking {
        val zips = (1..100).map { zip(it) }
        coEvery { zipRepository.getZipsToUpload() } returnsMany listOf(zips, emptyList())

        assertEquals(Result.success(), worker().doWork())

        coVerify(exactly = 100) { handler.uploadFile(any(), any(), any(), any(), any()) }
    }

    // ---- local log files ----

    @Test
    fun `local log files upload after the zips with no database id`() = runBlocking {
        val zipEntity = zip(1)
        val log = File(context.filesDir, "log_data_test.csv").apply { writeText("x") }
        created += log
        coEvery { zipRepository.getZipsToUpload() } returns listOf(zipEntity)
        val order = mutableListOf<Pair<String, Int?>>()
        val file = slot<File>()
        val id = slot<Int?>()
        coEvery { handler.uploadFile(capture(file), captureNullable(id), any(), any(), any()) } answers {
            order += file.captured.name to id.captured
            UploadResult.SUCCESS
        }

        assertEquals(Result.success(), worker().doWork())

        assertEquals(listOf("zip_1.zip" to 1, "log_data_test.csv" to null), order)
    }

    // ---- unexpected errors ----

    @Test
    fun `an unexpected error retries, logs it and releases the lock`() = runBlocking {
        coEvery { zipRepository.getZipsToUpload() } returns listOf(zip(1))
        coEvery { handler.uploadFile(any(), any(), any(), any(), any()) } throws IllegalStateException("boom")

        assertEquals(Result.retry(), worker().doWork())

        coVerify { logRepository.saveLog("UPLOAD_SERVICE_RUN_FAIL", match { it.contains("boom") }) }
        assertFalse(UploadWorker.mutex.isLocked)
        assertFalse(UploadWorker.isRunning)
    }

    @Test
    fun `a failure reading the queue retries`() = runBlocking {
        coEvery { zipRepository.getZipsToUpload() } throws IllegalStateException("db closed")

        assertEquals(Result.retry(), worker().doWork())

        coVerify { logRepository.saveLog("UPLOAD_SERVICE_RUN_FAIL", match { it.contains("db closed") }) }
    }

    @Test
    fun `no outcome ends in failure`() = runBlocking {
        // NOTE: the documented contract is that Result.failure is never returned. Run the
        // outcomes that could plausibly fail and check none does.
        val outcomes = listOf(
            UploadResult.TRANSIENT_FAILURE,
            UploadResult.CONFIGURATION_FAILURE,
            UploadResult.AUTHENTICATION_FAILURE
        )
        outcomes.forEach { outcome ->
            coEvery { zipRepository.getZipsToUpload() } returns listOf(zip(1))
            coEvery { handler.uploadFile(any(), any(), any(), any(), any()) } returns outcome
            val result = worker().doWork()
            assertTrue("$outcome -> $result", result != Result.failure())
        }
    }

    /**
     * The progress log as one string. Read from the manager's own list rather than its LiveData:
     * postValue goes through a process-wide main-thread handler that Robolectric rebinds for each
     * test, so a later test can see a stale value.
     */
    @Suppress("UNCHECKED_CAST")
    private fun progress(): String {
        val field = WorkerProgressManager::class.java.getDeclaredField("messages").apply { isAccessible = true }
        return (field.get(null) as Collection<String>).joinToString("\n")
    }

    private fun zip(id: Int): ScreenshotZipEntity {
        val file = File(context.cacheDir, "zip_$id.zip").apply { writeText("data") }
        created += file
        return ScreenshotZipEntity(file = file.path).also { it.id = id }
    }

    private fun worker(gate: ParticipantDataGate = ParticipantDataGate()): UploadWorker =
        TestListenableWorkerBuilder<UploadWorker>(context)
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
                    CaptureStateRepository(),
                    gate
                )
            })
            .build()
}
