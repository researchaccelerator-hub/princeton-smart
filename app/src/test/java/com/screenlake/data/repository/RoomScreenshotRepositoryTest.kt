package com.screenlake.data.repository

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.ScreenshotDatabase
import com.screenlake.data.database.entity.ScreenshotEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The logic the repository adds on top of ScreenshotDao: defaults, OCR marking and id paging. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RoomScreenshotRepositoryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ScreenshotDatabase
    private lateinit var repo: RoomScreenshotRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, ScreenshotDatabase::class.java).allowMainThreadQueries().build()
        repo = RoomScreenshotRepository(db.getScreenshotDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun waitingForOcr(i: Int) = ScreenshotEntity(
        timestamp = "2026-12-30T00:00:0${i}Z",
        type = "SCREENSHOT",
        isAppRestricted = false,
        filePath = "/shots/$i.jpg"
    )

    private fun readyToZip(i: Int) = waitingForOcr(i).apply {
        isOcrComplete = true
        appSegmentId = "seg"
    }

    @Test
    fun `max id is 0 for an empty table`() = runBlocking {
        assertEquals(0, repo.getMaxScreenshotId())

        repeat(3) { repo.insertScreenshot(waitingForOcr(it)) }

        assertEquals(3, repo.getMaxScreenshotId())
    }

    @Test
    fun `marking OCR complete stores empty text when there is none`() = runBlocking {
        // The zip query also needs an app segment, so the row has one.
        repo.insertScreenshot(waitingForOcr(0).apply { appSegmentId = "seg" })
        val row = repo.getScreenshotsToOcr(10).single()

        repo.setScreenToOcrComplete(row.apply { text = null })

        assertTrue(repo.getScreenshotsToOcr(10).isEmpty())
        assertEquals("", repo.getAllScreenshotsSortedByDateWhereOcrIsComplete(limit = 10, offset = 0).single().text)
    }

    @Test
    fun `marking OCR complete on a screenshot that was never saved changes nothing`() = runBlocking {
        repo.insertScreenshot(waitingForOcr(0).apply { appSegmentId = "seg" })

        repo.setScreenToOcrComplete(waitingForOcr(1).apply { id = null })

        assertEquals(1, repo.getScreenshotsToOcr(10).size)
    }

    @Test
    fun `OCR batches stop at the given max id`() = runBlocking {
        repeat(4) { repo.insertScreenshot(waitingForOcr(it)) }

        assertEquals(listOf(1, 2), repo.getScreenshotsToOcr(10, maxId = 2).map { it.id })
        assertEquals(4, repo.getScreenshotsToOcr(10).size)
    }

    @Test
    fun `paging by id returns the first page, then the rows after the last id`() {
        runBlocking { repeat(5) { repo.insertScreenshot(readyToZip(it)) } }

        val first = repo.getPaginateScreenshotsById(start = 0L, lastId = null, limit = 2)
        val second = repo.getPaginateScreenshotsById(start = 0L, lastId = first.last().id, limit = 2)
        val last = repo.getPaginateScreenshotsById(start = 0L, lastId = second.last().id, limit = 2)

        assertEquals(listOf(1, 2), first.map { it.id })
        assertEquals(listOf(3, 4), second.map { it.id })
        assertEquals(listOf(5), last.map { it.id })
    }
}
