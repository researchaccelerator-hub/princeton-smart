package com.screenlake.recorder.constants

import android.content.pm.ServiceInfo
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Screenshots stay on unless a researcher turns them off, and the session CSV needs a defined
 * value when they are off. SessionEntity.fps is a non-null Double, so that value is 0.0.
 */
class CaptureSettingsTest {

    @Test
    fun `screenshots are enabled by default`() {
        assertTrue(ResearchConfig.SCREENSHOTS_ENABLED)
    }

    @Test
    fun `session fps is the mapped interval while screenshots are enabled`() {
        assertEquals(5000.0, CaptureSettings.sessionFps(screenshotsEnabled = true, intervalMs = 5000L), 0.0)
    }

    @Test
    fun `session fps is the documented sentinel while screenshots are disabled`() {
        assertEquals(0.0, CaptureSettings.sessionFps(screenshotsEnabled = false, intervalMs = 5000L), 0.0)
        assertEquals(0.0, CaptureSettings.SESSION_FPS_SCREENSHOTS_DISABLED, 0.0)
    }

    @Test
    fun `enabled mode keeps the media projection type from Android 10`() {
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            CaptureSettings.foregroundServiceType(Build.VERSION_CODES.Q, screenshotsEnabled = true)
        )
        assertNull(CaptureSettings.foregroundServiceType(Build.VERSION_CODES.P, screenshotsEnabled = true))
    }

    @Test
    fun `disabled mode uses special use on Android 14 and later`() {
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            CaptureSettings.foregroundServiceType(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, screenshotsEnabled = false)
        )
        assertNull(CaptureSettings.foregroundServiceType(Build.VERSION_CODES.TIRAMISU, screenshotsEnabled = false))
    }
}
