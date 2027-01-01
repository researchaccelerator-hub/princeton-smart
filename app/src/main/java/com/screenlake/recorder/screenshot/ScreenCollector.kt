package com.screenlake.recorder.screenshot

import com.screenlake.data.database.entity.ScreenshotEntity
import com.screenlake.data.repository.ScreenshotRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Inserts captured screenshot rows. Its old zip and upload path was only run by
 * ScreenCollectorService, which was never declared or started, and was removed (AC-1557 step
 * 6.5): ZipFileWorker and UploadWorker do that work.
 */
@Singleton
class ScreenCollector @Inject constructor() {
    @Inject
    lateinit var screenshotRepository: ScreenshotRepository

    /**
     * Adds a screenshot to the database.
     *
     * @param screenshot The screenshot to be added.
     */
    suspend fun add(screenshot: ScreenshotEntity) {
        screenshotRepository.insertScreenshot(screenshot)
    }
}
