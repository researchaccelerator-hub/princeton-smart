package com.screenlake.recorder.services

import android.app.Application
import androidx.lifecycle.MutableLiveData
import com.screenlake.testutil.LiveDataTestSupport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The recording state a fresh service (and a sign-out) starts from: not recording, not paused,
 * a 5 minute pause length, and the screen-off gate armed. The pause and resume transitions
 * themselves live in private service methods and are not covered here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ScreenshotServiceInitialValuesCharacterizationTest {

    private val liveDatas: Map<String, MutableLiveData<*>> = mapOf(
        "isPaused" to ScreenshotService.isPaused,
        "isRunning" to ScreenshotService.isRunning,
        "pauseTiming" to ScreenshotService.pauseTiming,
        "isActionScreenOff" to ScreenshotService.isActionScreenOff,
        "manualOcr" to ScreenshotService.manualOcr,
        "optimizeUploads" to ScreenshotService.optimizeUploads,
        "offlineUpdates" to ScreenshotService.offlineUpdates,
        "uploadCountMsg" to ScreenshotService.uploadCountMsg
    )
    private val saved = mutableMapOf<String, Any?>()

    @Before
    fun setUp() {
        LiveDataTestSupport.runTasksImmediately()
        LiveDataTestSupport.clearPendingPost(*liveDatas.values.toTypedArray())
        liveDatas.forEach { (name, data) -> saved[name] = data.value }
    }

    @After
    fun tearDown() {
        @Suppress("UNCHECKED_CAST")
        liveDatas.forEach { (name, data) -> (data as MutableLiveData<Any?>).value = saved[name] }
        LiveDataTestSupport.restoreExecutor()
    }

    @Test
    fun `initial values reset a paused recording to idle with a 5 minute pause length`() {
        ScreenshotService.isPaused.value = true
        ScreenshotService.isRunning.value = true
        ScreenshotService.pauseTiming.value = 60_000L
        ScreenshotService.isActionScreenOff.value = false

        ScreenshotService.postInitialValues()

        assertEquals(false, ScreenshotService.isPaused.value)
        assertEquals(false, ScreenshotService.isRunning.value)
        assertEquals(300_000L, ScreenshotService.pauseTiming.value)
        assertEquals(true, ScreenshotService.isActionScreenOff.value)
        assertEquals(0, ScreenshotService.uploadCountMsg.value)
        assertEquals(0, ScreenshotService.offlineUpdates.value)
        assertEquals(false, ScreenshotService.manualOcr.value)
        assertEquals(false, ScreenshotService.optimizeUploads.value)
    }
}
