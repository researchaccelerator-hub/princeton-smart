package com.screenlake.data.repository

import com.screenlake.data.database.dao.ScreenshotDao
import com.screenlake.data.database.entity.ScreenshotEntity
import com.screenlake.data.model.ScreenshotStats
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import timber.log.Timber

/**
 * Captured screenshot rows: OCR progress and the batches read for zipping. Split out of
 * GeneralOperationsRepository (AC-1564) with no change in behavior.
 */
interface ScreenshotRepository {

    suspend fun insertScreenshot(screenshotData: ScreenshotEntity)

    fun deleteScreenshots(screenshots: List<Int>)

    /** Marks the row OCR-complete and stores its text (empty when there is none). */
    suspend fun setScreenToOcrComplete(screenshot: ScreenshotEntity)

    /** Rows that are OCR-complete or restricted, so ready to zip. */
    suspend fun getScreenshotCount(): Int

    /** Screenshots waiting for OCR, oldest first, up to the row with id [maxId]. */
    suspend fun getScreenshotsToOcr(limit: Int, maxId: Int = Int.MAX_VALUE): List<ScreenshotEntity>

    /** The highest row id, or 0 when the table is empty. */
    suspend fun getMaxScreenshotId(): Int

    suspend fun getAllScreenshotsSortedByDateWhereOcrIsComplete(limit: Int, offset: Int): List<ScreenshotEntity>

    /** Pages by id instead of offset: pass the last id of the previous page, or null for the first. */
    fun getPaginateScreenshotsById(start: Long, lastId: Int?, limit: Int): List<ScreenshotEntity>

    suspend fun deleteAll()

    /** The Stats screen numbers, emitted again whenever they change. */
    fun observeStats(): Flow<ScreenshotStats>
}

@Singleton
class RoomScreenshotRepository @Inject constructor(private val screenshotDao: ScreenshotDao) : ScreenshotRepository {

    override suspend fun insertScreenshot(screenshotData: ScreenshotEntity) {
        screenshotDao.insertScreenshot(screenshotData)
    }

    override fun deleteScreenshots(screenshots: List<Int>) {
        screenshotDao.deleteScreenshots(screenshots)
    }

    override suspend fun setScreenToOcrComplete(screenshot: ScreenshotEntity) {
        // No id: the row was never saved, so there is nothing to mark.
        val id = screenshot.id
        if (id == null) {
            Timber.w("OCR finished for a screenshot with no row")
            return
        }
        screenshotDao.setOcrComplete(id, true, screenshot.text ?: "")
    }

    override suspend fun getScreenshotCount(): Int = screenshotDao.getOcrCompleteOrRestrictedCount()

    override suspend fun getScreenshotsToOcr(limit: Int, maxId: Int): List<ScreenshotEntity> =
        screenshotDao.getAllScreenshotsSortedByDateWhereOcrIsNotComplete(limit = limit, offset = 0, maxId = maxId)

    override suspend fun getMaxScreenshotId(): Int = screenshotDao.getMaxId() ?: 0

    override suspend fun getAllScreenshotsSortedByDateWhereOcrIsComplete(
        limit: Int,
        offset: Int
    ): List<ScreenshotEntity> =
        screenshotDao.getAllScreenshotsSortedByDateWhereOcrIsComplete(limit = limit, offset = offset)

    override fun getPaginateScreenshotsById(start: Long, lastId: Int?, limit: Int): List<ScreenshotEntity> =
        if (lastId == null) {
            screenshotDao.getScreenshotsBatchByTime(start, limit)
        } else {
            screenshotDao.getScreenshotsBatchByTimeAndId(start, lastId, limit)
        }

    override suspend fun deleteAll() {
        screenshotDao.nukeTable()
    }

    override fun observeStats(): Flow<ScreenshotStats> =
        combine(screenshotDao.observeCounts(), screenshotDao.observeCountsByApp(), ::ScreenshotStats)
            .distinctUntilChanged()
}
