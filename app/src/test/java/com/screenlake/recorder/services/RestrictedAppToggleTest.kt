package com.screenlake.recorder.services

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.ScreenshotDatabase
import com.screenlake.data.database.entity.RestrictedAppPersistentEntity
import com.screenlake.data.model.RestrictedApp
import com.screenlake.data.repository.RestrictedAppRepository
import com.screenlake.recorder.viewmodels.RestrictedAppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * AC-1589: a switch on the Apps being Recorded screen must change what the capture filter treats
 * as restricted at once, for the toggled app only. This runs the screen's save path
 * ([RestrictedAppViewModel.updateAppIsUserRestricted]) against a real database and puts its result
 * where RestrictedAppFragment puts it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RestrictedAppToggleTest {

    private val clock = "com.google.android.deskclock"
    private val notes = "com.example.notes"

    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        ScreenshotDatabase::class.java
    ).allowMainThreadQueries().build()
    private val dao = db.getRestrictedAppDao()
    private val repository = RestrictedAppRepository(ApplicationProvider.getApplicationContext(), dao, Dispatchers.IO)

    private var savedNames: Map<String, String> = emptyMap()
    private var savedUserRestricted: HashSet<String>? = null

    @Before
    fun setUp() = runBlocking {
        savedNames = ScreenshotService.appNameVsPackageName
        savedUserRestricted = ScreenshotService.restrictedApps.value

        dao.insert(RestrictedAppPersistentEntity(appName = "Clock", packageName = clock, isUserRestricted = false))
        dao.insert(RestrictedAppPersistentEntity(appName = "Notes", packageName = notes, isUserRestricted = true))

        // What the service and the record screen load: names by package, and the restricted names.
        ScreenshotService.appNameVsPackageName = mapOf(clock to "Clock", notes to "Notes")
        ScreenshotService.restrictedApps.value = repository.userRestrictedAppNames()
    }

    @After
    fun tearDown() {
        ScreenshotService.appNameVsPackageName = savedNames
        ScreenshotService.restrictedApps.value = savedUserRestricted ?: hashSetOf()
        db.close()
    }

    /** The screen's switch: flips the app, saves it, and hands the capture filter the result. */
    private fun toggle(packageName: String, name: String, restricted: Boolean) = runBlocking {
        val id = dao.getRestrictedAppByPackageName(packageName).single().id
        val app = RestrictedApp(packageName, name, isUserRestricted = restricted, id = id)
        ScreenshotService.restrictedApps.value = RestrictedAppViewModel(repository).updateAppIsUserRestricted(app)
    }

    @Test
    fun `switching an app off restricts it at once and keeps the earlier restriction`() {
        assertFalse(ScreenshotService.isRestrictedApp(clock))
        assertTrue(ScreenshotService.isRestrictedApp(notes))

        toggle(clock, "Clock", restricted = true)

        assertTrue(ScreenshotService.isRestrictedApp(clock))
        assertTrue(ScreenshotService.isRestrictedApp(notes))
    }

    @Test
    fun `switching an app back on un-restricts only that app`() {
        toggle(clock, "Clock", restricted = true)

        toggle(clock, "Clock", restricted = false)

        assertFalse(ScreenshotService.isRestrictedApp(clock))
        assertTrue(ScreenshotService.isRestrictedApp(notes))
    }

    @Test
    fun `the set after a toggle is the saved restrictions by display name`() {
        toggle(clock, "Clock", restricted = true)

        assertEquals(hashSetOf("Clock", "Notes"), ScreenshotService.restrictedApps.value)
    }
}
