package com.screenlake.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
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
    fun `writers on different threads do not overwrite each other's counters`() = runBlocking {
        (1..1_000).map { i ->
            async(Dispatchers.Default) {
                if (i % 2 == 0) repository.setNotUploaded(i) else repository.setCapturedThisRun(i)
            }
        }.awaitAll()

        // Every write landed on its own field; the last value of each is one of its writes.
        val state = repository.uploadProgress.value
        assertEquals(0, state.notUploaded!! % 2)
        assertEquals(1, state.capturedThisRun!! % 2)
    }
}
