package com.screenlake.data.repository

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.screenlake.data.database.ScreenshotDatabase
import com.screenlake.data.database.entity.ScreenshotEntity
import com.screenlake.data.model.AppStat
import com.screenlake.data.model.ScreenshotCounts
import com.screenlake.data.model.ScreenshotStats
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Stats screen numbers come from one Room Flow (AC-1557 step 4.2). Each counter must match the
 * single `COUNT(*) ... WHERE` query it replaced, and the Flow must emit again after a write.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ScreenshotStatsFlowTest {

    private lateinit var db: ScreenshotDatabase
    private lateinit var repository: ScreenshotRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            ScreenshotDatabase::class.java
        ).allowMainThreadQueries().build()
        repository = RoomScreenshotRepository(db.getScreenshotDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun shot(app: String, restricted: Boolean?, ocr: Boolean, segment: String?) = ScreenshotEntity(
        currentAppInUse = app,
        isAppRestricted = restricted,
        isOcrComplete = ocr,
        appSegmentId = segment
    )

    @Test
    fun `an empty table gives zero counts`() = runBlocking {
        assertEquals(ScreenshotStats(ScreenshotCounts(), emptyList()), firstStats())
    }

    @Test
    fun `each counter matches its own where clause and a null restricted flag counts as neither`() = runBlocking {
        val dao = db.getScreenshotDao()
        dao.insertScreenshot(shot("com.a", restricted = true, ocr = false, segment = null))
        dao.insertScreenshot(shot("com.a", restricted = false, ocr = true, segment = "s1"))
        dao.insertScreenshot(shot("com.b", restricted = false, ocr = true, segment = null))
        dao.insertScreenshot(shot("com.a", restricted = null, ocr = false, segment = "s2"))

        val stats = firstStats()

        assertEquals(
            ScreenshotCounts(total = 4, restricted = 1, unrestricted = 2, ocrComplete = 2, noAppSegment = 2),
            stats.counts
        )
        assertEquals(dao.getRestrictedCount(), stats.counts.restricted)
        assertEquals(dao.getUnrestrictedCount(), stats.counts.unrestricted)
        assertEquals(listOf(AppStat("com.a", 3), AppStat("com.b", 1)), stats.byApp)
    }

    @Test
    fun `a write emits the new counts`() = runBlocking {
        repository.observeStats().test {
            assertEquals(0, awaitItem().counts.total)
            db.getScreenshotDao().insertScreenshot(shot("com.a", restricted = false, ocr = false, segment = null))
            // The two queries emit separately, so an item with only the per-app list updated can
            // come first. Wait for the total to change.
            var item = awaitItem()
            while (item.counts.total == 0) item = awaitItem()
            assertEquals(1, item.counts.total)
            cancelAndIgnoreRemainingEvents()
        }
    }

    private suspend fun firstStats(): ScreenshotStats {
        var stats: ScreenshotStats? = null
        repository.observeStats().test {
            stats = awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
        return stats!!
    }
}
