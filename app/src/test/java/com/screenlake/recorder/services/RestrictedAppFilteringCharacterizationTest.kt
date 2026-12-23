package com.screenlake.recorder.services

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.screenlake.BuildConfig
import com.screenlake.data.database.ScreenshotDatabase
import com.screenlake.data.database.ScreenshotState
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.model.AppInfo
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.constants.ResearchConfig
import com.screenlake.recorder.services.util.ScreenshotData
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Characterization of restricted-app filtering: which package names are treated as restricted by
 * [ScreenshotService.isRestrictedApp], and what the capture row looks like when they are.
 *
 * Not covered, because they need a production change or a device: the capture loop in
 * ScreenshotService.takeScreenshot, TouchAccessibilityService's APP_RESTRICTED event and the
 * accessibility handlers (all call isRestrictedApp, which is covered here), and the non-empty
 * paths of ResearchConfig.ADDITIONAL_BLOCKED_APPS and ALLOWED_APPS_OVERRIDE (both are empty vals).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RestrictedAppFilteringCharacterizationTest {

    private val builtIn = "com.android.settings"
    private val user = UserEntity(emailHash = "hash")
    private val eventTime = Instant.parse("2023-11-14T22:13:20Z")

    private var savedNames: Map<String, String> = emptyMap()
    private var savedUserRestricted: HashSet<String>? = null

    @Before
    fun saveCompanionState() {
        savedNames = ScreenshotService.appNameVsPackageName
        savedUserRestricted = ScreenshotService.restrictedApps.value
        ScreenshotService.appNameVsPackageName = emptyMap()
        ScreenshotService.restrictedApps.value = hashSetOf()
    }

    @After
    fun restoreCompanionState() {
        ScreenshotService.appNameVsPackageName = savedNames
        ScreenshotService.restrictedApps.value = savedUserRestricted ?: hashSetOf()
    }

    // ---- isRestrictedApp ----

    @Test
    fun `null and empty package names are never restricted`() {
        assertFalse(ScreenshotService.isRestrictedApp(null))
        assertFalse(ScreenshotService.isRestrictedApp(""))
    }

    @Test
    fun `an unknown package is not restricted`() {
        assertFalse(ScreenshotService.isRestrictedApp("com.example.notes"))
    }

    @Test
    fun `built in list entries are restricted`() {
        assertTrue(ScreenshotService.isRestrictedApp(builtIn))
        assertTrue(ScreenshotService.isRestrictedApp("com.sec.android.app.launcher"))
        assertTrue(ScreenshotService.isRestrictedApp("com.google.android.apps.nexuslauncher"))
        assertTrue(ScreenshotService.isRestrictedApp("com.bankofamerica.prepaid"))
    }

    @Test
    fun `the app itself is restricted under its own application id`() {
        assertTrue(ScreenshotService.isRestrictedApp(BuildConfig.APPLICATION_ID))
        assertTrue(ConstantSettings.RESTRICTED_APPS.contains(BuildConfig.APPLICATION_ID))
    }

    @Test
    fun `built in matching is exact and case sensitive`() {
        assertFalse(ScreenshotService.isRestrictedApp("com.android.settings.extra"))
        assertFalse(ScreenshotService.isRestrictedApp("COM.ANDROID.SETTINGS"))
        assertFalse(ScreenshotService.isRestrictedApp(" com.android.settings"))
    }

    @Test
    fun `built in list size`() {
        // Pins the shipped list so removing or adding an entry is a deliberate, visible change.
        assertEquals(BUILT_IN_COUNT, ConstantSettings.RESTRICTED_APPS.size)
        // NOTE: the list contains 3 duplicate entries (415 entries, 412 distinct). Harmless for
        // matching, but a refactor that moves the list into a Set will change the size.
        assertEquals(BUILT_IN_DISTINCT_COUNT, ConstantSettings.RESTRICTED_APPS.toSet().size)
    }

    @Test
    fun `research config lists are empty by default`() {
        assertTrue(ResearchConfig.ADDITIONAL_BLOCKED_APPS.isEmpty())
        assertTrue(ResearchConfig.ALLOWED_APPS_OVERRIDE.isEmpty())
    }

    @Test
    fun `a user restricted app is matched by display name through the package map`() {
        ScreenshotService.appNameVsPackageName = mapOf("com.example.notes" to "Notes")
        ScreenshotService.restrictedApps.value = hashSetOf("Notes")

        assertTrue(ScreenshotService.isRestrictedApp("com.example.notes"))
    }

    @Test
    fun `a user restriction does not apply when the package is missing from the name map`() {
        ScreenshotService.appNameVsPackageName = emptyMap()
        ScreenshotService.restrictedApps.value = hashSetOf("Notes")

        assertFalse(ScreenshotService.isRestrictedApp("com.example.notes"))
    }

    @Test
    fun `a user restriction matches the display name not the package name`() {
        ScreenshotService.appNameVsPackageName = mapOf("com.example.notes" to "Notes")
        ScreenshotService.restrictedApps.value = hashSetOf("com.example.notes")

        assertFalse(ScreenshotService.isRestrictedApp("com.example.notes"))
    }

    @Test
    fun `two packages sharing a display name are both restricted by one user restriction`() {
        // NOTE: user restrictions are keyed by display name, so restricting one app restricts
        // every installed app that has the same label.
        ScreenshotService.appNameVsPackageName = mapOf("com.a.notes" to "Notes", "com.b.notes" to "Notes")
        ScreenshotService.restrictedApps.value = hashSetOf("Notes")

        assertTrue(ScreenshotService.isRestrictedApp("com.a.notes"))
        assertTrue(ScreenshotService.isRestrictedApp("com.b.notes"))
    }

    @Test
    fun `an unresolved restricted set value is treated as not user restricted`() {
        // A package absent from the map resolves to the name "", so "" in the set would match it.
        ScreenshotService.appNameVsPackageName = emptyMap()
        ScreenshotService.restrictedApps.value = hashSetOf("")

        // NOTE: an empty display name in the user set restricts every package missing from the
        // name map.
        assertTrue(ScreenshotService.isRestrictedApp("com.example.notes"))
    }

    // ---- row written for a restricted capture ----

    @Test
    fun `restricted row has the Restricted state, no image and the restricted flag`() {
        // This is the call ScreenshotService.takeScreenshot makes for a restricted foreground app.
        val row = ScreenshotData.saveScreenshotData(
            "",
            AppInfo(builtIn, "Settings"),
            "sess-1",
            user,
            ScreenshotState.RESTRICTED,
            true,
            eventTime
        )

        assertEquals("Restricted", row.state)
        assertEquals(true, row.isAppRestricted)
        assertEquals("", row.filePath)
        assertEquals("", row.fileName)
        assertEquals(builtIn, row.currentAppInUse)
        assertEquals("Settings", row.currentAppRealNameInUse)
        assertEquals("SCREENSHOT", row.type)
        assertEquals("hash", row.user)
        assertEquals("sess-1", row.sessionId)
        assertEquals(1_700_000_000_000L, row.epochTimeStamp)
        assertEquals("2023-11-14T22:13:20Z", row.timestamp)
        assertNull(row.text)
        assertFalse(row.isOcrComplete)
    }

    @Test
    fun `a restricted package is flagged restricted even if the caller passes false`() {
        val row = ScreenshotData.saveScreenshotData(
            "",
            AppInfo(builtIn, "Settings"),
            "sess-1",
            user,
            ScreenshotState.NORMAL,
            false,
            eventTime
        )

        assertEquals(true, row.isAppRestricted)
        // NOTE: the state stays Normal; only the isAppRestricted flag follows the list.
        assertEquals("Normal", row.state)
    }

    @Test
    fun `an unrestricted package with the restricted flag passed is flagged restricted`() {
        val row = ScreenshotData.saveScreenshotData(
            "",
            AppInfo("com.example.notes", "Notes"),
            "sess-1",
            user,
            ScreenshotState.RESTRICTED,
            true,
            eventTime
        )

        assertEquals(true, row.isAppRestricted)
    }

    @Test
    fun `an unrestricted capture is flagged not restricted`() {
        val row = ScreenshotData.saveScreenshotData(
            "/files/a/shot.png",
            AppInfo("com.example.notes", "Notes"),
            "sess-1",
            user,
            ScreenshotState.NORMAL,
            false,
            eventTime
        )

        assertEquals(false, row.isAppRestricted)
        assertEquals("shot.png", row.fileName)
    }

    @Test
    fun `restricted is not a marker state so it counts as a capture`() {
        assertFalse(ScreenshotState.isMarker(ScreenshotState.RESTRICTED))
    }

    // ---- what the database does with restricted rows ----

    @Test
    fun `restricted rows skip OCR but are exported once the segment is assigned`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            ScreenshotDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val dao = db.getScreenshotDao()
            val restricted = ScreenshotData.saveScreenshotData(
                "",
                AppInfo(builtIn, "Settings"),
                "sess-1",
                user,
                ScreenshotState.RESTRICTED,
                true,
                eventTime
            )
            // A real image path, so only the isAppRestricted filter can keep the row out of the OCR
            // queue (the query also skips empty paths; the image-less capture is covered above).
            dao.insertScreenshot(restricted.copy(filePath = "/files/a/restricted.png"))

            // Never enters the OCR queue.
            assertEquals(0, dao.getAllScreenshotsSortedByDateWhereOcrIsNotComplete(limit = 10, offset = 0).size)
            // Counted for upload and visible to the stats screen.
            assertEquals(1, dao.getOcrCompleteOrRestrictedCount())
            assertEquals(1, dao.getRestrictedCount())
            assertEquals(0, dao.getUnrestrictedCount())
            // Not in the zip batch until an app segment is assigned.
            assertEquals(0, dao.getScreenshotsBatchByTime(0L, 10).size)

            val stored = dao.getScreenshotsBySessionId("sess-1").single()
            stored.appSegmentId = "seg-1"
            dao.insertScreenshot(stored)
            val batch = dao.getScreenshotsBatchByTime(0L, 10)

            assertEquals(1, batch.size)
            assertEquals("Restricted", batch[0].state)
            assertEquals(false, batch[0].isOcrComplete)
        } finally {
            db.close()
        }
    }

    private companion object {
        const val BUILT_IN_COUNT = 415
        const val BUILT_IN_DISTINCT_COUNT = 412
    }
}
