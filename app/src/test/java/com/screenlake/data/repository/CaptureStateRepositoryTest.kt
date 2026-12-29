package com.screenlake.data.repository

import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
