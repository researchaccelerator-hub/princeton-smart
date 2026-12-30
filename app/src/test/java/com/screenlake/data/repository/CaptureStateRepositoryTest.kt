package com.screenlake.data.repository

import com.screenlake.data.database.entity.UserEntity
import com.screenlake.recorder.constants.ResearchConfig
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureStateRepositoryTest {

    private val repository = CaptureStateRepository()

    @Test
    fun `counters start unreported so the screen keeps its views as they are`() {
        assertEquals(UploadProgress(), repository.uploadProgress.value)
        assertNull(repository.uploadProgress.value.capturedThisRun)
    }

    @Test
    fun `each setter changes only its own counters`() {
        repository.setNotUploaded(40)
        repository.setUploadCounts(uploadedTotal = 120, lastBatch = 20)
        repository.setUploadFractionComplete(0.5)
        repository.setCapturedThisRun(3)

        assertEquals(
            UploadProgress(
                capturedThisRun = 3,
                uploadedTotal = 120,
                lastBatchUploaded = 20,
                notUploaded = 40,
                uploadFractionComplete = 0.5
            ),
            repository.uploadProgress.value
        )
    }

    @Test
    fun `reset zeroes only the run's capture count`() {
        repository.setCapturedThisRun(7)
        repository.setNotUploaded(40)

        repository.resetCapturedThisRun()

        assertEquals(0, repository.uploadProgress.value.capturedThisRun)
        assertEquals(40, repository.uploadProgress.value.notUploaded)
    }

    @Test
    fun `two writers on different threads never lose each other's update`() {
        val barrier = CyclicBarrier(2)
        val rounds = 5_000
        val failures = mutableListOf<String>()
        for (round in 1..rounds) {
            // Both threads wait at the barrier, then write their own field at the same moment.
            // A non-atomic read-copy-write would let one of them put back the other's old value.
            val first = thread {
                barrier.await()
                repository.setNotUploaded(round)
            }
            val second = thread {
                barrier.await()
                repository.setCapturedThisRun(round)
            }
            first.join()
            second.join()
            val state = repository.uploadProgress.value
            if (state.notUploaded != round || state.capturedThisRun != round) {
                failures += "round $round: notUploaded=${state.notUploaded} capturedThisRun=${state.capturedThisRun}"
            }
        }
        assertEquals(emptyList<String>(), failures.take(5))
    }

    // Posted writes, run from a queue standing in for the main looper.
    private val mainQueue = ArrayDeque<Runnable>()

    private fun runMainQueue() {
        while (mainQueue.isNotEmpty()) mainQueue.removeFirst().run()
    }

    private fun queued() = repository.apply { postToMain = { mainQueue.addLast(it) } }

    @Test
    fun `run state starts unset`() {
        assertEquals(RunState(), repository.runState.value)
        assertNull(repository.isRunning)
    }

    @Test
    fun `a posted write applies only when the main thread runs it`() {
        val repo = queued()
        repo.postRunning(true)
        assertNull(repo.isRunning)

        runMainQueue()

        assertEquals(true, repo.isRunning)
    }

    @Test
    fun `posts made before the main thread runs are merged and the latest wins`() {
        val repo = queued()
        repo.postPausedTimer("Resuming in 4:59")
        repo.postPausedTimer("Resuming in 4:58")
        repo.postPausedTimer("")

        assertEquals(1, mainQueue.size)
        runMainQueue()
        assertEquals("", repo.runState.value.pausedTimer)
    }

    @Test
    fun `a pending post overrides a later immediate set, as LiveData postValue does`() {
        val repo = queued()
        repo.postPaused(false)
        repo.setPaused(true)
        assertEquals(true, repo.isPaused)

        runMainQueue()

        assertEquals(false, repo.isPaused)
    }

    @Test
    fun `initial run state is not running, not paused, with a 5 minute pause`() {
        val repo = queued()
        repo.setRunning(true)
        repo.setPaused(true)
        repo.postPauseTiming(60_000L)
        runMainQueue()

        repo.postInitialRunState()
        runMainQueue()

        assertEquals(false, repo.isRunning)
        assertEquals(false, repo.isPaused)
        assertEquals(300_000L, repo.pauseTiming)
    }

    @Test
    fun `settings start unset and each setter applies at once`() {
        assertEquals(CaptureSettings(), repository.settings.value)

        repository.setScreenshotInterval(2_000L)
        repository.setUploadOverWifi(false)
        repository.setUploadOverPower(true)
        repository.setOptimizeUploads(true)

        assertEquals(
            CaptureSettings(
                screenshotInterval = 2_000L,
                uploadOverWifi = false,
                uploadOverPower = true,
                optimizeUploads = true
            ),
            repository.settings.value
        )
    }

    @Test
    fun `reset settings restores the study defaults with optimization off`() {
        repository.setUploadOverWifi(false)
        repository.setUploadOverPower(true)
        repository.setOptimizeUploads(true)

        repository.resetSettings(5_000L)

        assertEquals(
            CaptureSettings(
                screenshotInterval = 5_000L,
                uploadOverWifi = ResearchConfig.UPLOAD_OVER_WIFI_ONLY,
                uploadOverPower = ResearchConfig.UPLOAD_OVER_POWER_ONLY,
                optimizeUploads = false
            ),
            repository.settings.value
        )
    }

    @Test
    fun `only one caller can claim the consent prompt until it ends`() {
        assertEquals(false, repository.isProjectionPromptInFlight)

        assertEquals(true, repository.tryStartProjectionPrompt())
        assertEquals(false, repository.tryStartProjectionPrompt())
        assertEquals(true, repository.isProjectionPromptInFlight)

        repository.endProjectionPrompt()

        assertEquals(false, repository.isProjectionPromptInFlight)
        assertEquals(true, repository.tryStartProjectionPrompt())
    }

    @Test
    fun `concurrent claims of the consent prompt let exactly one through`() {
        val threads = 8
        repeat(1_000) {
            repository.endProjectionPrompt()
            val barrier = CyclicBarrier(threads)
            val wins = AtomicInteger()
            (1..threads).map {
                thread {
                    barrier.await()
                    if (repository.tryStartProjectionPrompt()) wins.incrementAndGet()
                }
            }.forEach { it.join() }
            assertEquals(1, wins.get())
        }
    }

    @Test
    fun `a suppression is consumed by the first resume that checks it`() {
        assertEquals(false, repository.consumeProjectionPromptSuppression())

        repository.setProjectionPromptSuppressedUntilUnlock(true)

        assertEquals(true, repository.consumeProjectionPromptSuppression())
        assertEquals(false, repository.consumeProjectionPromptSuppression())

        repository.setProjectionPromptSuppressedUntilUnlock(true)
        repository.setProjectionPromptSuppressedUntilUnlock(false)
        assertEquals(false, repository.consumeProjectionPromptSuppression())
    }

    @Test
    fun `status starts with no upload and zero times`() {
        assertEquals(ServiceStatus(), repository.status.value)
        assertNull(repository.status.value.lastUploadSuccessful)
        assertEquals(0L, repository.status.value.lastIsAliveTime)
    }

    @Test
    fun `each status setter changes only its own field`() {
        repository.setLastUploadResult(true)
        repository.setLastUploadTime(1_000L)
        repository.setLastOcrTime(2_000L)
        repository.setLastIsAliveTime(3_000L)
        repository.setLastUploadResult(false)

        assertEquals(
            ServiceStatus(
                lastUploadSuccessful = false,
                lastUploadTime = 1_000L,
                lastOcrTime = 2_000L,
                lastIsAliveTime = 3_000L
            ),
            repository.status.value
        )
    }

    @Test
    fun `a new session id replaces the current one and is returned`() {
        val first = repository.sessionId

        val started = repository.startNewSessionId()

        assertEquals(started, repository.sessionId)
        assertNotEquals(first, started)
    }

    @Test
    fun `each repository starts with its own session id`() {
        assertNotEquals(CaptureStateRepository().sessionId, CaptureStateRepository().sessionId)
    }

    @Test
    fun `the last unlock time is unset until an unlock sets it`() {
        assertNull(repository.lastUnlockTime)

        repository.setLastUnlockTime(1_700_000_000_000L)

        assertEquals(1_700_000_000_000L, repository.lastUnlockTime)
    }

    @Test
    fun `the user starts empty and a set replaces it`() {
        assertNull(repository.user.emailHash)

        val participant = UserEntity(emailHash = "hash1")
        repository.setUser(participant)

        assertEquals("hash1", repository.user.emailHash)
        assertSame(participant, repository.user)
    }

    @Test
    fun `a keep values request is consumed by the first check`() {
        assertFalse(repository.consumeKeepValuesOnNextCreate())

        repository.markKeepValuesOnNextCreate()

        assertTrue(repository.consumeKeepValuesOnNextCreate())
        assertFalse(repository.consumeKeepValuesOnNextCreate())
    }

    @Test
    fun `the stopped session id is unset until a stop sets it and can be cleared`() {
        assertNull(repository.stoppedSessionId)

        repository.setStoppedSessionId("s1")
        assertEquals("s1", repository.stoppedSessionId)

        repository.setStoppedSessionId(null)
        assertNull(repository.stoppedSessionId)
    }
}
