package com.screenlake.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.dao.AccessibilityEventDao
import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.database.entity.AccessibilityEventEntity
import com.screenlake.data.database.entity.UserEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomAccessibilityEventRepositoryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val accessibilityEventDao = mockk<AccessibilityEventDao>(relaxed = true)

    private val participantData = ParticipantDataGate()
    private val captureState = CaptureStateRepository()
    private val userDao = mockk<UserDao>(relaxed = true)

    private fun buildRepository(scope: TestScope = TestScope()) = RoomAccessibilityEventRepository(
        context,
        accessibilityEventDao,
        scope,
        StandardTestDispatcher(scope.testScheduler),
        participantData,
        captureState,
        userDao
    )

    @Before
    fun clearSessionState() {
        context.getSharedPreferences("accessibility_session_state_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // Fire-and-forget writes go through the injected application scope (AC-1562), so they still
    // finish after the service, receiver or worker that started them is gone.
    @Test
    fun `save of one event writes it on the app scope`() = runTest {
        val repo = buildRepository(this)
        val event = AccessibilityEventEntity(eventType = "SCREEN_OFF", eventTime = 1L)

        repo.save(event)
        coVerify(exactly = 0) { accessibilityEventDao.save(any<AccessibilityEventEntity>()) }

        advanceUntilIdle()

        coVerify(exactly = 1) { accessibilityEventDao.save(event) }
    }

    @Test
    fun `an insert asked for holds up a sign-out until it is written`() = runTest {
        val repo = buildRepository(this)
        val event = AccessibilityEventEntity(eventType = "SCREEN_TEXT", eventTime = 1L)

        repo.save(event)
        assertTrue(participantData.beginChange())
        assertEquals("the insert is still pending", 1, participantData.writerCount.value)

        advanceUntilIdle()

        coVerify(exactly = 1) { accessibilityEventDao.save(event) }
        assertEquals(0, participantData.writerCount.value)
    }

    @Test
    fun `events during a sign-out are dropped, not left behind`() = runTest {
        val repo = buildRepository(this)
        participantData.beginChange()

        repo.save(AccessibilityEventEntity(eventType = "SCREEN_TEXT", eventTime = 1L))
        repo.saveAll(listOf(AccessibilityEventEntity(eventType = "SCREEN_TEXT", eventTime = 2L)))
        advanceUntilIdle()

        coVerify(exactly = 0) { accessibilityEventDao.save(any<AccessibilityEventEntity>()) }
        verify(exactly = 0) { accessibilityEventDao.save(any<List<AccessibilityEventEntity>>()) }
    }

    @Test
    fun `saveAll writes the batch immediately`() {
        val events = listOf(AccessibilityEventEntity(eventType = "TEXT", eventTime = 2L))

        buildRepository().saveAll(events)

        verify(exactly = 1) { accessibilityEventDao.save(events) }
    }

    @Test
    fun `getPending reads one batch`() = runTest {
        buildRepository().getPending()

        coVerify(exactly = 1) {
            accessibilityEventDao.getAllAccessibilityEvents(AccessibilityEventRepository.BATCH_SIZE)
        }
    }

    @Test
    fun `isSessionActive defaults to false when never set`() {
        assertFalse(buildRepository().isSessionActive())
    }

    @Test
    fun `markSessionActive makes isSessionActive return true`() {
        val repo = buildRepository()

        repo.markSessionActive()

        assertTrue(repo.isSessionActive())
    }

    @Test
    fun `markSessionInactive makes isSessionActive return false`() {
        val repo = buildRepository()
        repo.markSessionActive()

        repo.markSessionInactive()

        assertFalse(repo.isSessionActive())
    }

    @Test
    fun `session state persists across instances and keeps the earlier prefs file`() {
        // Kept on disk under the name GeneralOperationsRepository used, so a process restart or
        // an app upgrade keeps the flag.
        buildRepository().markSessionActive()

        assertTrue(buildRepository().isSessionActive())
        assertTrue(
            context.getSharedPreferences("accessibility_session_state_prefs", Context.MODE_PRIVATE)
                .getBoolean("accessibility_session_active", false)
        )
    }

    private fun sessionStart(emailHash: String?) =
        AccessibilityEventEntity(user = emailHash, eventType = "SESSION_START", eventTime = 1L)

    @Test
    fun `after a sign-out, an event for the participant is not saved`() = runTest {
        val repo = buildRepository(this)
        val users = UserRepository(userDao, captureState)
        users.insertUser(UserEntity(email = "a@example.com", emailHash = "hash-a"))
        users.deleteUser()
        coEvery { userDao.getUserOrNull() } returns null

        repo.saveForParticipant { sessionStart(it) }
        advanceUntilIdle()

        coVerify(exactly = 0) { accessibilityEventDao.save(any<AccessibilityEventEntity>()) }
        assertEquals(0, participantData.writerCount.value)
    }

    @Test
    fun `after an account switch, SESSION_START carries the new participant`() = runTest {
        val repo = buildRepository(this)
        val users = UserRepository(userDao, captureState)
        users.insertUser(UserEntity(email = "a@example.com", emailHash = "hash-a"))
        users.deleteUser()
        users.insertUser(UserEntity(email = "b@example.com", emailHash = "hash-b"))

        repo.saveForParticipant { sessionStart(it) }
        advanceUntilIdle()

        coVerify(exactly = 1) { accessibilityEventDao.save(match<AccessibilityEventEntity> { it.user == "hash-b" }) }
    }

    @Test
    fun `with no participant loaded yet, the user row is read`() = runTest {
        val repo = buildRepository(this)
        coEvery { userDao.getUserOrNull() } returns UserEntity(email = "a@example.com", emailHash = "hash-a")

        repo.saveForParticipant { sessionStart(it) }
        advanceUntilIdle()

        coVerify(exactly = 1) { accessibilityEventDao.save(match<AccessibilityEventEntity> { it.user == "hash-a" }) }
    }

    @Test
    fun `a database failure loses the event, not the process, and releases the write`() = runTest {
        val repo = buildRepository(this)
        coEvery { accessibilityEventDao.save(any<AccessibilityEventEntity>()) } throws IllegalStateException("disk")
        coEvery { userDao.getUserOrNull() } throws IllegalStateException("disk")

        // An exception reaching the test scope would fail this test, as it would end the app.
        repo.save(AccessibilityEventEntity(eventType = "SCREEN_TEXT", eventTime = 1L))
        repo.saveForParticipant { sessionStart(it) }
        advanceUntilIdle()

        assertEquals(0, participantData.writerCount.value)
    }
}
