package com.screenlake.recorder.screenshot

import com.screenlake.data.database.entity.ScreenshotEntity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Saves captured screenshot rows for ScreenshotService. Its old zip, upload, metrics and
 * panelist-status loop was only run by ScreenCollectorService, which was never declared or
 * started, and was removed (AC-1557 step 6.5).
 */
@Singleton
class ScreenCollectorSvc @Inject constructor(private val screenCollector: ScreenCollector) {
    /**
     * Adds a screenshot to the screen collector.
     *
     * @param screenshot The screenshot to be added.
     */
    suspend fun add(screenshot: ScreenshotEntity) {
        screenCollector.add(screenshot)
    }
}
