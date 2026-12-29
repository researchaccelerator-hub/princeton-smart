package com.screenlake.data.repository

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.ScreenshotDatabase
import com.screenlake.data.database.ScreenshotState
import com.screenlake.data.database.entity.ScreenshotEntity
import com.screenlake.data.database.entity.SessionTempEntity
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.recorder.services.ScreenshotService
import com.screenlake.recorder.utilities.TimeUtility
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * How a recording session is written: the SessionEntity fields buildCurrentSession computes, the
 * stop reason, the gap since the previous session, the per-day count, and what segmenting a
 * finished session does. Uses an in-memory Room database and a fixed clock.
 *
 * The service decides when a session starts and ends (unlock, screen off, Stop, destroy); those
 * paths are private to ScreenshotService and are not covered here. This is what they all call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class GeneralOperationsRepositorySessionCharacterizationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ScreenshotDatabase
    private lateinit var repo: GeneralOperationsRepository

    private lateinit var originalLocale: Locale
    private lateinit var originalZone: TimeZone
    private lateinit var originalUser: UserEntity
    private lateinit var originalSessionId: String

    // 2023-11-14T22:13:20Z. Midnight UTC of that day is 2023-11-14T00:00:00Z.
    private val t0 = 1_700_000_000_000L

    @Before
    fun setUp() {
        originalLocale = Locale.getDefault()
        originalZone = TimeZone.getDefault()
        originalUser = ScreenshotService.user
        originalSessionId = ScreenshotService.sessionId
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        ScreenshotService.user = UserEntity(emailHash = "hash1")
        ScreenshotService.sessionId = "session-1"

        db = Room.inMemoryDatabaseBuilder(context, ScreenshotDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = GeneralOperationsRepository(
            context = context,
            logEventDao = mockk(relaxed = true),
            accessibilityEventDao = mockk(relaxed = true),
            appSegmentDao = db.getAppSegmentDao(),
            panelDao = mockk(relaxed = true),
            sessionDao = db.getSessionDao(),
            screenshotDao = db.getScreenshotDao(),
            screenshotZipDao = mockk(relaxed = true),
            userDao = mockk(relaxed = true),
            uploadHistoryDao = mockk(relaxed = true),
            uploadDailyDao = mockk(relaxed = true),
            restrictedAppDao = mockk(relaxed = true),
            packageEventDao = mockk(relaxed = true)
        )
        repo.captureState = CaptureStateRepository()
        mockkObject(TimeUtility)
    }

    @After
    fun tearDown() {
        unmockkObject(TimeUtility)
        db.close()
        ScreenshotService.user = originalUser
        ScreenshotService.sessionId = originalSessionId
        Locale.setDefault(originalLocale)
        TimeZone.setDefault(originalZone)
    }

    private fun clockAt(epochMs: Long) {
        every { TimeUtility.getCurrentTimestamp() } returns Date(epochMs)
        every { TimeUtility.getCurrentTimestampDefaultTimezone() } returns Date(epochMs)
    }

    private fun startSession(startMs: Long) {
        repo.currentSession = SessionTempEntity(sessionStart = Instant.ofEpochMilli(startMs))
    }

    /** Ends the current session at [endMs] and saves it, as every stop path does. */
    private suspend fun endAndSave(endMs: Long, reason: String? = null) {
        clockAt(endMs)
        if (reason == null) repo.buildCurrentSession(0.2) else repo.buildCurrentSession(0.2, reason)
        repo.saveSession(repo.currentSession)
    }

    // ---- the fields of one session ----

    @Test
    fun `a first session records its times, duration, ids and stop reason`() = runBlocking {
        startSession(t0)

        endAndSave(t0 + 90_000, "USER_STOP")

        val saved = db.getSessionDao().getMostRecent().single()
        assertEquals("hash1", saved.user)
        assertEquals(t0, saved.sessionStartEpoch)
        assertEquals(t0 + 90_000, saved.sessionEndEpoch)
        assertEquals("2023-11-14T22:13:20Z", saved.sessionStart)
        assertEquals("2023-11-14T22:14:50Z", saved.sessionEnd)
        assertEquals(90_000L, saved.sessionDuration)
        assertEquals("session-1", saved.sessionId)
        assertEquals("USER_STOP", saved.stopReason)
        assertEquals(1, saved.sessionCountPerDay)
    }

    @Test
    fun `the stop reason is UNKNOWN unless one is given`() = runBlocking {
        startSession(t0)

        endAndSave(t0 + 1_000)

        assertEquals("UNKNOWN", db.getSessionDao().getMostRecent().single().stopReason)
    }

    @Test
    fun `each stop reason is stored as given`() = runBlocking {
        listOf("USER_STOP", "SERVICE_DESTROYED", "SCREEN_OFF", "anything else").forEachIndexed { i, reason ->
            ScreenshotService.sessionId = "s$i"
            startSession(t0 + i * 10_000L)
            endAndSave(t0 + i * 10_000L + 1_000, reason)
        }

        val reasons = db.getSessionDao().getMostRecent().associate { it.sessionId to it.stopReason }
        assertEquals(
            mapOf("s0" to "USER_STOP", "s1" to "SERVICE_DESTROYED", "s2" to "SCREEN_OFF", "s3" to "anything else"),
            reasons
        )
    }

    @Test
    fun `tenant and panel come from the placeholder constants, not from the user`() = runBlocking {
        ScreenshotService.user = UserEntity(emailHash = "hash1", tenantId = "real_tenant", panelId = "real_panel")
        startSession(t0)

        endAndSave(t0 + 1_000)

        // NOTE: buildCurrentSession writes UserEntity.TENANT_ID / PANEL_ID ("general_1"), never the
        // participant's own tenantId and panelId.
        val saved = db.getSessionDao().getMostRecent().single()
        assertEquals("general_1", saved.tenantId)
        assertEquals("general_1", saved.panelId)
    }

    @Test
    fun `the fps column holds the screenshot interval in milliseconds`() = runBlocking {
        startSession(t0)

        endAndSave(t0 + 1_000)

        // NOTE: despite the name, the value is the interval for the active preset (0.2 fps maps
        // to 5000 ms), not frames per second.
        assertEquals(5000.0, db.getSessionDao().getMostRecent().single().fps, 0.0)
    }

    @Test
    fun `a session with no user hash records a null user`() = runBlocking {
        ScreenshotService.user = UserEntity()
        startSession(t0)

        endAndSave(t0 + 1_000)

        assertNull(db.getSessionDao().getMostRecent().single().user)
    }

    // ---- new session versus continued session ----

    @Test
    fun `seconds since last active is zero for the first session`() = runBlocking {
        startSession(t0)

        endAndSave(t0 + 60_000)

        assertEquals(0L, db.getSessionDao().getMostRecent().single().secondsSinceLastActive)
    }

    @Test
    fun `seconds since last active is the gap in milliseconds since the previous session ended`() = runBlocking {
        startSession(t0)
        endAndSave(t0 + 60_000)

        startSession(t0 + 60_000 + 600_000)
        endAndSave(t0 + 60_000 + 600_000 + 30_000)

        val second = db.getSessionDao().getMostRecentSingle()!!
        // NOTE: the name says seconds; the value is milliseconds (10 minutes = 600000).
        assertEquals(600_000L, second.secondsSinceLastActive)
        assertEquals(30_000L, second.sessionDuration)
    }

    @Test
    fun `a session that starts before the previous one ended gets a gap of zero`() = runBlocking {
        startSession(t0)
        endAndSave(t0 + 60_000)

        startSession(t0 + 30_000)
        endAndSave(t0 + 90_000)

        assertEquals(
            0L,
            db.getSessionDao().getMostRecent().first {
                it.sessionStartEpoch == t0 + 30_000
            }.secondsSinceLastActive
        )
    }

    @Test
    fun `there is no timeout, a long gap is just a larger gap value`() = runBlocking {
        startSession(t0)
        endAndSave(t0 + 1_000)

        val threeDays = 3 * 24 * 60 * 60 * 1000L
        startSession(t0 + threeDays)
        endAndSave(t0 + threeDays + 1_000)

        val second = db.getSessionDao().getMostRecentSingle()!!
        assertEquals(threeDays - 1_000, second.secondsSinceLastActive)
    }

    @Test
    fun `the previous session is the one that started last, not the one that ended last`() = runBlocking {
        // A runs 10:00 to 12:00, B runs 11:00 to 11:30 (saved out of order).
        val hour = 3_600_000L
        val a = t0 - (t0 % hour)
        startSession(a)
        endAndSave(a + 2 * hour)
        startSession(a + hour)
        endAndSave(a + hour + 30 * 60_000L)

        startSession(a + 3 * hour)
        endAndSave(a + 3 * hour + 1_000)

        // Gap is measured from B's end (11:30), the latest start, not A's end (12:00).
        val c = db.getSessionDao().getMostRecentSingle()!!
        assertEquals(a + 3 * hour, c.sessionStartEpoch)
        assertEquals(a + 3 * hour - (a + hour + 30 * 60_000L), c.secondsSinceLastActive)
    }

    @Test
    fun `the session count counts sessions that started since local midnight plus the one being saved`() = runBlocking {
        // A non-UTC zone, so local midnight and UTC midnight differ. t0 is 14:13 PST on
        // 2023-11-14; local midnight is 08:00 UTC. The "yesterday 23:00" session (07:00 UTC)
        // falls after UTC midnight but before local midnight, so counting by UTC day would
        // give [1, 2, 3] here instead of [1, 1, 2].
        val zone = ZoneId.of("America/Los_Angeles")
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        val midnight = Instant.ofEpochMilli(t0).atZone(zone).truncatedTo(ChronoUnit.DAYS).toInstant().toEpochMilli()
        assertEquals(Instant.parse("2023-11-14T08:00:00Z").toEpochMilli(), midnight)

        startSession(midnight - 3_600_000L) // yesterday 23:00 local
        endAndSave(midnight - 3_000_000L)
        startSession(midnight + 3_600_000L) // today 01:00 local
        endAndSave(midnight + 3_700_000L)
        startSession(t0)
        endAndSave(t0 + 1_000)

        val counts = db.getSessionDao().getMostRecent().sortedBy { it.sessionStartEpoch }.map { it.sessionCountPerDay }
        // Yesterday's own session is 1; today's first is 1 (yesterday is not counted); then 2.
        assertEquals(listOf(1, 1, 2), counts)
    }

    @Test
    fun `a session that starts after the clock reading used for the count is not counted`() = runBlocking {
        // Sessions whose start is later than now are outside BETWEEN start-of-day AND now.
        startSession(t0 + 10 * 60_000L)
        endAndSave(t0 + 11 * 60_000L)
        startSession(t0)
        endAndSave(t0 + 5_000L)

        val second = db.getSessionDao().getMostRecent().first { it.sessionStartEpoch == t0 }
        assertEquals(1, second.sessionCountPerDay)
    }

    // ---- saving ----

    @Test
    fun `saving the same session twice writes two rows`() = runBlocking {
        startSession(t0)
        endAndSave(t0 + 1_000, "USER_STOP")

        // NOTE: SessionTempEntity.toSession() makes a new row each time (no id), so a session
        // saved by both a Stop and a later destroy would be exported twice with the same
        // session id. ScreenshotService prevents that with sessionSavedByUserStop, not the
        // repository.
        repo.saveSession(repo.currentSession)

        val rows = db.getSessionDao().getMostRecent()
        assertEquals(2, rows.size)
        assertEquals(setOf("session-1"), rows.map { it.sessionId }.toSet())
    }

    @Test
    fun `a session end that was never set is saved as the text null with no epoch`() = runBlocking {
        val temp = SessionTempEntity(sessionStart = Instant.ofEpochMilli(t0), sessionId = "open")

        repo.saveSession(temp)

        // NOTE: toSession() uses string interpolation, so a missing end becomes "null".
        val saved = db.getSessionDao().getMostRecent().single()
        assertEquals("null", saved.sessionEnd)
        assertNull(saved.sessionEndEpoch)
    }

    // ---- segmenting a finished session ----

    private fun shot(second: Long, app: String, state: String = ScreenshotState.NORMAL, session: String = "s1") =
        ScreenshotEntity(
            user = "u",
            currentAppInUse = app,
            epochTimeStamp = t0 + second * 1000,
            timestamp = Instant.ofEpochMilli(t0 + second * 1000).toString(),
            sessionId = session,
            state = state
        )

    @Test
    fun `segmenting a session writes its segments and points every row at one`() = runBlocking {
        val shots = db.getScreenshotDao()
        listOf(
            shot(0, "news"),
            shot(5, "news"),
            shot(10, "launcher", ScreenshotState.PAUSE_START),
            shot(60, "launcher", ScreenshotState.PAUSE_END),
            shot(65, "chat")
        ).forEach { shots.insertScreenshot(it) }

        repo.saveAllSessionSegments()

        val segments = db.getAppSegmentDao().getAppSegmentsBySessionId(listOf("s1")).sortedBy { it.appSegmentStart }
        assertEquals(listOf("news", "chat"), segments.map { it.appTitle })
        assertEquals(listOf("NA", "news"), segments.map { it.appPrev1 })
        val rows = shots.getScreenshotsBySessionId("s1")
        assertEquals(5, rows.size)
        assertEquals(setOf(segments[0].appSegmentId, segments[1].appSegmentId), rows.map { it.appSegmentId }.toSet())
    }

    @Test
    fun `segmenting twice with no new rows does not add segments`() = runBlocking {
        db.getScreenshotDao().insertScreenshot(shot(0, "news"))
        db.getScreenshotDao().insertScreenshot(shot(5, "chat"))

        repo.saveAllSessionSegments()
        repo.saveAllSessionSegments()

        assertEquals(2, db.getAppSegmentDao().getAppSegmentsBySessionId(listOf("s1")).size)
    }

    @Test
    fun `a row added after segmenting makes the whole session segment again and duplicates its segments`() =
        runBlocking {
            db.getScreenshotDao().insertScreenshot(shot(0, "news"))
            db.getScreenshotDao().insertScreenshot(shot(5, "chat"))
            repo.saveAllSessionSegments()

            db.getScreenshotDao().insertScreenshot(shot(10, "chat"))
            repo.saveAllSessionSegments()

            // NOTE: the old segments are not removed, so the session now has 2 + 2 segments. This is
            // why ScreenshotService segments only once, after the last row of a Stop has landed.
            val segments = db.getAppSegmentDao().getAppSegmentsBySessionId(listOf("s1"))
            assertEquals(4, segments.size)
            val rowSegmentIds = db.getScreenshotDao().getScreenshotsBySessionId("s1").map { it.appSegmentId }.toSet()
            assertEquals(2, rowSegmentIds.size)
            // Two of the four segments are orphans: no row points at them any more.
            assertEquals(2, segments.count { it.appSegmentId !in rowSegmentIds })
        }

    @Test
    fun `sessions are segmented separately`() = runBlocking {
        db.getScreenshotDao().insertScreenshot(shot(0, "news", session = "s1"))
        db.getScreenshotDao().insertScreenshot(shot(5, "news", session = "s2"))

        repo.saveAllSessionSegments()

        assertEquals(1, db.getAppSegmentDao().getAppSegmentsBySessionId(listOf("s1")).size)
        assertEquals(1, db.getAppSegmentDao().getAppSegmentsBySessionId(listOf("s2")).size)
    }
}
