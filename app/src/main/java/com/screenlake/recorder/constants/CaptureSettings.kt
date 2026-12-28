package com.screenlake.recorder.constants

import android.content.pm.ServiceInfo
import android.os.Build

/**
 * Decisions that depend on whether screenshots are enabled, kept free of Android service state so
 * they can be unit tested. Callers pass ResearchConfig.SCREENSHOTS_ENABLED.
 */
object CaptureSettings {

    /** Session fps recorded when screenshots are disabled. */
    const val SESSION_FPS_SCREENSHOTS_DISABLED = 0.0

    /** Value stored in the session's fps column. [intervalMs] is the existing mapped value. */
    fun sessionFps(screenshotsEnabled: Boolean, intervalMs: Long): Double =
        if (screenshotsEnabled) intervalMs.toDouble() else SESSION_FPS_SCREENSHOTS_DISABLED

    /**
     * Foreground service type to start ScreenshotService with, or null for an untyped start.
     * The media projection type throws on Android 14+ without screen sharing consent, so the
     * accessibility-only mode uses specialUse there.
     */
    fun foregroundServiceType(sdk: Int, screenshotsEnabled: Boolean): Int? = when {
        screenshotsEnabled && sdk >= Build.VERSION_CODES.Q ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION

        !screenshotsEnabled && sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE

        else -> null
    }
}
