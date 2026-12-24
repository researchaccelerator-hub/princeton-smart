package com.screenlake.recorder.screenshot

import com.screenlake.data.database.ScreenshotState
import com.screenlake.data.database.entity.ScreenshotEntity
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where app segments start and end around pauses, locks and resumes, and the duration each one
 * gets. AppSegmentMarkerTest pins that markers never split a segment; this pins the boundaries,
 * durations and neighbour fields that the exported app segment CSV is built from.
 */
class AppSegmentBoundaryCharacterizationTest {

    private val base = 1_700_000_000L

    private fun row(
        second: Long,
        app: String?,
        state: String = ScreenshotState.NORMAL,
        session: String = "session"
    ): ScreenshotEntity {
        val time = Instant.ofEpochSecond(base + second)
        return ScreenshotEntity(
            user = "u",
            currentAppInUse = app,
            epochTimeStamp = time.toEpochMilli(),
            timestamp = time.toString(),
            sessionId = session,
            state = state
        )
    }

    @Test
    fun `a pause in one app and a resume in another splits at the first capture after the resume`() {
        val rows = listOf(
            row(0, "news"),
            row(5, "news"),
            row(10, "launcher", ScreenshotState.PAUSE_START),
            row(300, "launcher", ScreenshotState.PAUSE_END),
            row(305, "chat"),
            row(310, "chat")
        )

        val result = DataTransformation.groupAndSortData(rows)

        assertEquals(listOf("news", "chat"), result.appSegments.map { it.appTitle })
        // The pause start and end both belong to the segment that was running before the pause.
        val newsId = result.appSegments[0].appSegmentId
        assertEquals(listOf(newsId, newsId, newsId, newsId), rows.take(4).map { it.appSegmentId })
        assertEquals(result.appSegments[1].appSegmentId, rows[4].appSegmentId)
        assertEquals(result.appSegments[1].appSegmentId, rows[5].appSegmentId)
        // So the segment before the pause spans the whole pause: 0 s to 300 s.
        assertEquals((base) * 1000, result.appSegments[0].appSegmentStart)
        assertEquals((base + 300) * 1000, result.appSegments[0].appSegmentEnd)
        assertEquals(300_000L + 3_000L, result.appSegments[0].appSegmentDuration)
    }

    @Test
    fun `a lock and unlock in the same app keep one segment that spans the locked time`() {
        val rows = listOf(
            row(0, "news"),
            row(2, "launcher", ScreenshotState.SCREEN_LOCKED),
            row(600, "launcher", ScreenshotState.SCREEN_UNLOCKED),
            row(602, "news")
        )

        val result = DataTransformation.groupAndSortData(rows)

        assertEquals(1, result.appSegments.size)
        assertEquals(base * 1000, result.appSegments[0].appSegmentStart)
        assertEquals((base + 602) * 1000, result.appSegments[0].appSegmentEnd)
        // NOTE: a last (or only) segment gets its plain span with no 3 s allowance.
        assertEquals(602_000L, result.appSegments[0].appSegmentDuration)
    }

    @Test
    fun `an earlier segment gets 3 seconds added and a one-row earlier segment gets exactly 3 seconds`() {
        val rows = listOf(
            row(0, "a"),
            row(10, "b"),
            row(14, "b"),
            row(20, "c")
        )

        val result = DataTransformation.groupAndSortData(rows)

        assertEquals(listOf("a", "b", "c"), result.appSegments.map { it.appTitle })
        assertEquals(listOf(3_000L, 4_000L + 3_000L, 3L), result.appSegments.map { it.appSegmentDuration })
    }

    @Test
    fun `a last segment with one row has a duration of 3 not 3000`() {
        // NOTE: earlier single-row segments get 3000 ms, the last gets 3. The units differ
        // between the two branches in DataTransformation.groupAndSortData.
        val result = DataTransformation.groupAndSortData(listOf(row(0, "only")))

        assertEquals(3L, result.appSegments.single().appSegmentDuration)
    }

    @Test
    fun `rows are sorted by epoch before grouping and the input list is not reordered`() {
        val late = row(20, "b")
        val early = row(0, "a")
        val input = listOf(late, early)

        val result = DataTransformation.groupAndSortData(input)

        assertEquals(listOf("a", "b"), result.appSegments.map { it.appTitle })
        assertEquals(listOf(late, early), input)
    }

    @Test
    fun `a segment takes its session id from its first row even if later rows differ`() {
        val rows = listOf(
            row(0, "news", session = "s1"),
            row(5, "news", session = "s2")
        )

        val result = DataTransformation.groupAndSortData(rows)

        // NOTE: segmentation looks only at the app, so rows of two sessions merge into one
        // segment labelled with the first session. It works today because the repository
        // segments one session at a time.
        assertEquals("s1", result.appSegments.single().sessionId)
    }

    @Test
    fun `a row with no app starts its own segment and an app change back starts another`() {
        val rows = listOf(
            row(0, "a"),
            row(5, null),
            row(10, "a")
        )

        val result = DataTransformation.groupAndSortData(rows)

        assertEquals(listOf("a", null, "a"), result.appSegments.map { it.appTitle })
    }

    @Test
    fun `an empty input gives no segments`() {
        val result = DataTransformation.groupAndSortData(emptyList())

        assertEquals(0, result.appSegments.size)
        assertEquals(0, result.screenshots.size)
    }

    @Test
    fun `a leading marker run is named after the first capture even when the app differs from the marker app`() {
        val rows = listOf(
            row(0, "launcher", ScreenshotState.SCREEN_UNLOCKED),
            row(1, "launcher", ScreenshotState.PAUSE_END),
            row(5, "news"),
            row(9, "chat")
        )

        val result = DataTransformation.groupAndSortData(rows)

        assertEquals(listOf("news", "chat"), result.appSegments.map { it.appTitle })
        assertEquals(base * 1000, result.appSegments[0].appSegmentStart)
    }

    @Test
    fun `neighbour fields point to the apps around each segment and NA past the ends`() {
        val rows = listOf(
            row(0, "a"),
            row(10, "b"),
            row(20, "c"),
            row(30, "d"),
            row(40, "e"),
            row(50, "f")
        )

        val segments = DataTransformation.getAppSegmentData(rows)!!.appSegments

        val first = segments[0]
        assertEquals(
            listOf("NA", "NA", "NA", "NA", "b"),
            listOf(first.appPrev1, first.appPrev2, first.appPrev3, first.appPrev4, first.appNext1)
        )
        val last = segments[5]
        assertEquals(
            listOf("e", "d", "c", "b", "NA"),
            listOf(last.appPrev1, last.appPrev2, last.appPrev3, last.appPrev4, last.appNext1)
        )
    }

    @Test
    fun `a neighbour with an empty or missing app title is NA`() {
        val rows = listOf(row(0, "a"), row(10, ""), row(20, "c"))

        val segments = DataTransformation.getAppSegmentData(rows)!!.appSegments

        assertEquals("NA", segments[0].appNext1)
        assertEquals("NA", segments[2].appPrev1)
        assertTrue(segments[1].appTitle.isNullOrEmpty())
    }

    @Test
    fun `getAppSegmentData of null is null`() {
        assertNull(DataTransformation.getAppSegmentData(null))
    }
}
