package com.screenlake.recorder.services

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.ScreenshotDatabase
import com.screenlake.data.database.entity.RestrictedAppPersistentEntity
import com.screenlake.data.model.RestrictedApp
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.RestrictedAppRepository
import com.screenlake.recorder.viewmodels.RestrictedAppViewModel
import io.mockk.every
import io.mockk.spyk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
 * ([RestrictedAppViewModel.updateAppIsUserRestricted]) against a real database and checks the
 * capture filter straight after.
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
    private val captureState = CaptureStateRepository()
    private val repository = repositoryFor(captureState)

    private fun repositoryFor(state: CaptureStateRepository) =
        RestrictedAppRepository(ApplicationProvider.getApplicationContext(), dao, state, Dispatchers.IO)

    @Before
    fun setUp() = runBlocking {
        dao.insert(RestrictedAppPersistentEntity(appName = "Clock", packageName = clock, isUserRestricted = false))
        dao.insert(RestrictedAppPersistentEntity(appName = "Notes", packageName = notes, isUserRestricted = true))

        // What the service and the record screen load: names by package, and the restricted names.
        captureState.setAppNamesByPackage(mapOf(clock to "Clock", notes to "Notes"))
        captureState.setUserRestrictedAppNames(repository.userRestrictedAppNames())
    }

    @After
    fun tearDown() {
        db.close()
    }

    /** The screen's switch: flips the app and saves it. */
    private fun toggle(packageName: String, name: String, restricted: Boolean) = runBlocking {
        val id = dao.getRestrictedAppByPackageName(packageName).single().id
        val app = RestrictedApp(packageName, name, isUserRestricted = restricted, id = id)
        RestrictedAppViewModel(repository).updateAppIsUserRestricted(app)
    }

    @Test
    fun `switching an app off restricts it at once and keeps the earlier restriction`() {
        assertFalse(captureState.isRestrictedApp(clock))
        assertTrue(captureState.isRestrictedApp(notes))

        toggle(clock, "Clock", restricted = true)

        assertTrue(captureState.isRestrictedApp(clock))
        assertTrue(captureState.isRestrictedApp(notes))
    }

    @Test
    fun `switching an app back on un-restricts only that app`() {
        toggle(clock, "Clock", restricted = true)

        toggle(clock, "Clock", restricted = false)

        assertFalse(captureState.isRestrictedApp(clock))
        assertTrue(captureState.isRestrictedApp(notes))
    }

    @Test
    fun `the set after a toggle is the saved restrictions by display name`() {
        toggle(clock, "Clock", restricted = true)

        assertEquals(setOf("Clock", "Notes"), captureState.userRestrictedAppNames)
    }

    @Test
    fun `a slower earlier toggle cannot apply over a later one`() = runBlocking {
        // The first toggle (Clock off) reads the table, then holds before applying {Clock, Notes}
        // until the second toggle (Notes back on) has applied {Clock}, or 1 s has passed.
        // Unserialized, the first then applies its older read last, leaving Notes wrongly restricted.
        val firstHasRead = CountDownLatch(1)
        val secondApplied = CountDownLatch(1)
        val state = spyk(CaptureStateRepository())
        every { state.setUserRestrictedAppNames(any()) } answers {
            val names = firstArg<Set<String>>()
            if (names == setOf("Clock", "Notes")) {
                firstHasRead.countDown()
                secondApplied.await(1, TimeUnit.SECONDS)
            }
            callOriginal()
            if (names == setOf("Clock")) secondApplied.countDown()
        }
        val viewModel = RestrictedAppViewModel(repositoryFor(state))
        val clockId = dao.getRestrictedAppByPackageName(clock).single().id
        val notesId = dao.getRestrictedAppByPackageName(notes).single().id

        val first = async(Dispatchers.IO) {
            viewModel.updateAppIsUserRestricted(RestrictedApp(clock, "Clock", true, id = clockId))
        }
        firstHasRead.await(5, TimeUnit.SECONDS)
        val second = async(Dispatchers.IO) {
            viewModel.updateAppIsUserRestricted(RestrictedApp(notes, "Notes", false, id = notesId))
        }
        first.await()
        second.await()

        assertEquals(setOf("Clock"), state.userRestrictedAppNames)
        assertEquals(hashSetOf("Clock"), repository.userRestrictedAppNames())
    }
}
