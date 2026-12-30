package com.screenlake.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.dao.AccessibilityEventDao
import com.screenlake.data.database.entity.AccessibilityEventEntity
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Fire-and-forget writes go through the injected application scope (AC-1562), so they still
 * finish after the service, receiver or worker that started them is gone.
 */
@RunWith(RobolectricTestRunner::class)
class GeneralOperationsRepositoryAppScopeTest {

    private val accessibilityEventDao = mockk<AccessibilityEventDao>(relaxed = true)

    private fun buildRepository(scope: TestScope): GeneralOperationsRepository {
        val context: Context = ApplicationProvider.getApplicationContext()
        val repo = GeneralOperationsRepository(
            context = context,
            accessibilityEventDao = accessibilityEventDao,
            appSegmentDao = mockk(relaxed = true),
            panelDao = mockk(relaxed = true),
            sessionDao = mockk(relaxed = true),
            screenshotDao = mockk(relaxed = true),
            screenshotZipDao = mockk(relaxed = true),
            userDao = mockk(relaxed = true),
            uploadHistoryDao = mockk(relaxed = true),
            uploadDailyDao = mockk(relaxed = true),
            restrictedAppDao = mockk(relaxed = true),
            packageEventDao = mockk(relaxed = true)
        )
        repo.appScope = scope
        repo.ioDispatcher = StandardTestDispatcher(scope.testScheduler)
        return repo
    }

    @Test
    fun `save of one accessibility event writes it on the app scope`() = runTest {
        val repo = buildRepository(this)
        val event = AccessibilityEventEntity(eventType = "SCREEN_OFF", eventTime = 1L)

        repo.save(event)
        coVerify(exactly = 0) { accessibilityEventDao.save(any<AccessibilityEventEntity>()) }

        advanceUntilIdle()

        coVerify(exactly = 1) { accessibilityEventDao.save(event) }
    }
}
