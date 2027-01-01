package com.screenlake.data.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a sign-out may deal with the data: no recording service and no capture writer. */
class CaptureIdleTest {

    private val captureState = CaptureStateRepository()

    @Test
    fun `idle with no recording service`() {
        assertTrue(captureState.captureIdle.value)
    }

    @Test
    fun `a destroyed service with an insert still running is not idle until the insert ends`() {
        captureState.onCaptureServiceCreated()
        captureState.beginCaptureWrite() // a screenshot row insert on the app scope
        assertFalse(captureState.captureIdle.value)

        captureState.onCaptureServiceDestroyed()
        assertFalse("the insert outlives the service", captureState.captureIdle.value)

        captureState.endCaptureWrite()
        assertTrue(captureState.captureIdle.value)
    }

    @Test
    fun `writers finishing do not make a running service idle`() {
        captureState.onCaptureServiceCreated()
        captureState.beginCaptureWrite()
        captureState.endCaptureWrite()

        assertFalse(captureState.captureIdle.value)
    }

    @Test
    fun `with several writers it is idle only after the last ends`() {
        captureState.beginCaptureWrite() // the capture loop unwinding
        captureState.beginCaptureWrite() // the final session save
        captureState.endCaptureWrite()
        assertFalse(captureState.captureIdle.value)

        captureState.endCaptureWrite()
        assertTrue(captureState.captureIdle.value)
    }
}
