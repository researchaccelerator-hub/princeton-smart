package com.screenlake.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.dao.AccessibilityEventDao
import com.screenlake.data.database.entity.AccessibilityEventEntity
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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

    private fun buildRepository(scope: TestScope = TestScope()) = RoomAccessibilityEventRepository(
        context,
        accessibilityEventDao,
        scope,
        StandardTestDispatcher(scope.testScheduler)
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
}
