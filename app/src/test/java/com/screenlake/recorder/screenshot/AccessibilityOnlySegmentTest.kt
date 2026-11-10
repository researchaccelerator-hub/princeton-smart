package com.screenlake.recorder.screenshot

import com.screenlake.data.database.ScreenshotState
import com.screenlake.data.database.entity.ScreenshotEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * With screenshots disabled the service still writes one row per interval, with no image. Those
 * rows must behave like capture rows (not state markers) so app segments still follow the app
 * in front. A marker row never starts or splits a segment.
 */
class AccessibilityOnlySegmentTest {

    @Test
    fun `disabled rows are not markers`() {
        assertFalse(ScreenshotState.isMarker(ScreenshotState.SCREENSHOTS_DISABLED))
        assertTrue(ScreenshotState.isMarker(ScreenshotState.PAUSE_START))
    }

    @Test
    fun `disabled rows still split segments by app`() {
        val rows = listOf(
            row(0, "com.example.news"),
            row(5, "com.example.news"),
            row(10, "com.example.chat"),
            row(15, "com.example.chat"),
        )

        val result = DataTransformation.groupAndSortData(rows)

        assertEquals(listOf("com.example.news", "com.example.chat"), result.appSegments.map { it.appTitle })
        assertTrue(result.screenshots.all { it.appSegmentId != null })
    }

    private fun row(second: Long, app: String): ScreenshotEntity {
        val time = Instant.ofEpochSecond(1_700_000_000L + second)
        return ScreenshotEntity(
            currentAppInUse = app,
            epochTimeStamp = time.toEpochMilli(),
            timestamp = time.toString(),
            sessionId = "session",
            state = ScreenshotState.SCREENSHOTS_DISABLED
        )
    }
}
