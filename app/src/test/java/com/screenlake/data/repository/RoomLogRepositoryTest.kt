package com.screenlake.data.repository

import com.screenlake.data.database.dao.LogEventDao
import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.database.entity.LogEventEntity
import com.screenlake.data.database.entity.UserEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RoomLogRepositoryTest {

    private val logEventDao = mockk<LogEventDao>(relaxed = true)
    private val userDao = mockk<UserDao>(relaxed = true)
    private val amplifyRepository = mockk<AmplifyRepository>(relaxed = true)

    private fun buildRepository(scope: TestScope) = RoomLogRepository(
        logEventDao = logEventDao,
        userDao = userDao,
        amplifyRepository = amplifyRepository,
        appScope = scope,
        ioDispatcher = StandardTestDispatcher(scope.testScheduler)
    )

    private fun savedLog(): LogEventEntity {
        val log = slot<LogEventEntity>()
        coVerify(exactly = 1) { logEventDao.saveException(capture(log)) }
        return log.captured
    }

    @Test
    fun `saveLog stamps the signed-in email`() = runTest {
        every { amplifyRepository.email } returns "participant-hash"

        buildRepository(this).saveLog("UPLOAD", "ok")

        val log = savedLog()
        assertEquals("UPLOAD", log.event)
        assertEquals("ok", log.msg)
        assertEquals("participant-hash", log.user)
    }

    // Boot and shutdown logs are written from a fresh process where no screen has set
    // AmplifyRepository.email yet. They must still carry the participant from the stored user.

    @Test
    fun `saveLogForStoredUser uses the stored user when no screen has set the email`() = runTest {
        every { amplifyRepository.email } returns ""
        coEvery { userDao.getUser() } returns UserEntity(email = "participant@example.com")

        buildRepository(this).saveLogForStoredUser("PHONE_POWER_STATE", "POWER_ON")

        val log = savedLog()
        assertEquals("PHONE_POWER_STATE", log.event)
        assertEquals("POWER_ON", log.msg)
        assertEquals("participant@example.com", log.user)
    }

    @Test
    fun `saveLogForStoredUser uses the signed-in email when it is already set`() = runTest {
        every { amplifyRepository.email } returns "signed-in@example.com"
        coEvery { userDao.getUser() } returns UserEntity(email = "stored@example.com")

        buildRepository(this).saveLogForStoredUser("PHONE_POWER_STATE", "POWER_OFF")

        assertEquals("signed-in@example.com", savedLog().user)
    }

    @Test
    fun `saveLogForStoredUser still logs the event when no user is stored`() = runTest {
        every { amplifyRepository.email } returns ""
        coEvery { userDao.getUser() } throws NullPointerException("no user row")

        buildRepository(this).saveLogForStoredUser("PHONE_POWER_STATE", "POWER_ON")

        assertEquals("", savedLog().user)
    }

    // Fire-and-forget writes go through the injected application scope (AC-1562), so they still
    // finish after the service, receiver or worker that started them is gone.

    @Test
    fun `saveLogInBackground writes the log row on the app scope`() = runTest {
        every { amplifyRepository.email } returns "participant-hash"
        val repo = buildRepository(this)

        repo.saveLogInBackground("INIT_TESSERACT", "failed")
        coVerify(exactly = 0) { logEventDao.saveException(any()) }

        advanceUntilIdle()

        val log = savedLog()
        assertEquals("INIT_TESSERACT", log.event)
        assertEquals("failed", log.msg)
        assertEquals("participant-hash", log.user)
    }

    @Test
    fun `reads, counts and deletes pass through to the DAO`() = runTest {
        val rows = listOf(LogEventEntity("A", "", "u"))
        coEvery { logEventDao.getLogsFrom(limit = 10, offset = 20) } returns rows
        coEvery { logEventDao.logCount() } returns 7
        val repo = buildRepository(this)

        assertEquals(rows, repo.getLogs(10, 20))
        assertEquals(7, repo.logCount())
        repo.deleteLogEvents(listOf(1, 2))
        coVerify { logEventDao.deleteLogEvents(listOf(1, 2)) }
    }
}
