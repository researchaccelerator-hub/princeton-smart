package com.screenlake.data.database.dao

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.ScreenshotDatabase
import com.screenlake.data.database.ScreenshotState
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.model.AppInfo
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.recorder.services.util.ScreenshotData
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rows written with screenshots disabled must be selectable by the queries ZipFileWorker uses
 * (count and batch), once an app segment is assigned.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DisabledRowsZipEligibilityTest {

    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        ScreenshotDatabase::class.java
    ).allowMainThreadQueries().build()
    private val dao = db.getScreenshotDao()
    private val app = AppInfo("com.example.app", "Example")
    private val user = UserEntity(emailHash = "hash")

    @After
    fun close() = db.close()

    private fun disabledRow() = ScreenshotData.accessibilityOnlyRow(CaptureStateRepository(), app, "session-1", user)

    @Test
    fun `disabled rows are counted and batched once they have an app segment`() = runBlocking {
        repeat(3) { dao.insertScreenshot(disabledRow().apply { appSegmentId = "seg-1" }) }

        assertEquals(3, dao.getOcrCompleteOrRestrictedCount())
        val batch = dao.getScreenshotsBatchByTime(0L, 10)
        assertEquals(3, batch.size)
        assertEquals(ScreenshotState.SCREENSHOTS_DISABLED, batch[0].state)
        assertEquals("", batch[0].filePath)
        val next = dao.getScreenshotsBatchByTimeAndId(0L, batch[0].id!!, 10)
        assertEquals(2, next.size)
    }

    @Test
    fun `disabled rows never enter the OCR queue`() = runBlocking {
        dao.insertScreenshot(disabledRow())
        assertEquals(0, dao.getAllScreenshotsSortedByDateWhereOcrIsNotComplete(limit = 10, offset = 0).size)
    }

    @Test
    fun `a row without the OCR complete flag would never be exported`() = runBlocking {
        // Documents the original bug: the same row minus isOcrComplete is invisible to the zip.
        dao.insertScreenshot(
            disabledRow().apply {
                isOcrComplete = false
                appSegmentId = "seg-1"
            }
        )

        assertEquals(0, dao.getOcrCompleteOrRestrictedCount())
        assertEquals(0, dao.getScreenshotsBatchByTime(0L, 10).size)
    }
}
