package com.screenlake.recorder.services

import com.screenlake.data.repository.CaptureStateRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The screen and OCR flags a fresh service (and a sign-out) start from: no OCR requested and the
 * screen-off gate armed. The pause and resume transitions themselves live in private service
 * methods and are not covered here.
 */
class ScreenshotServiceInitialValuesCharacterizationTest {

    private val mainQueue = ArrayDeque<Runnable>()
    private val captureState = CaptureStateRepository().apply { postToMain = { mainQueue.addLast(it) } }

    private fun runMainQueue() {
        while (mainQueue.isNotEmpty()) mainQueue.removeFirst().run()
    }

    @Test
    fun `both flags start unset in a new process`() {
        assertNull(captureState.isOcrRequested)
        assertNull(captureState.isScreenOffGateArmed)
    }

    @Test
    fun `initial values reset the flags once the main thread runs the posts`() {
        captureState.setScreenOffGateArmed(false)
        captureState.postOcrRequested(true)
        runMainQueue()

        captureState.postInitialScreenAndOcrFlags()
        assertEquals(false, captureState.isScreenOffGateArmed)
        assertEquals(true, captureState.isOcrRequested)

        runMainQueue()
        assertEquals(true, captureState.isScreenOffGateArmed)
        assertEquals(false, captureState.isOcrRequested)
    }

    @Test
    fun `posts made before the main thread runs are merged and the latest wins`() {
        captureState.postScreenOffGateArmed(false)
        captureState.postScreenOffGateArmed(true)
        captureState.postOcrRequested(true)
        captureState.postOcrRequested(false)

        runMainQueue()

        assertEquals(true, captureState.isScreenOffGateArmed)
        assertEquals(false, captureState.ocrRequested.value)
    }

    @Test
    fun `a zipped file name is reported as a duplicate the second time`() {
        assertEquals(true, captureState.recordZippedFileName("a.jpg"))
        assertEquals(true, captureState.recordZippedFileName("b.jpg"))
        assertEquals(false, captureState.recordZippedFileName("a.jpg"))
    }
}
