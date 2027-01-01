package com.screenlake.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.dao.PanelDao
import com.screenlake.data.database.dao.UserDao
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AccountRepositoryCredentialFailureTest {

    private lateinit var userDao: UserDao

    private fun buildRepository(): AccountRepository {
        val context: Context = ApplicationProvider.getApplicationContext()
        userDao = mockk(relaxed = true)
        return AccountRepository(
            context = context,
            panelDao = mockk<PanelDao>(relaxed = true),
            userDao = userDao,
            cloudAuthentication = mockk(relaxed = true),
            captureState = mockk(relaxed = true),
            logRepository = mockk(relaxed = true),
            accessibilityEventRepository = mockk(relaxed = true),
            packageEventRepository = mockk(relaxed = true),
            sessionRepository = mockk(relaxed = true),
            screenshotRepository = mockk(relaxed = true),
            screenshotZipRepository = mockk(relaxed = true),
            authRepository = mockk(relaxed = true),
            credentialStore = mockk(relaxed = true),
            cloudSession = mockk(relaxed = true),
            participantData = ParticipantDataGate()
        )
    }

    @Test
    fun `count starts at zero`() {
        val repo = buildRepository()

        assertEquals(0, repo.getCredentialFailureCount())
    }

    @Test
    fun `increment returns and persists the new count`() {
        val repo = buildRepository()

        assertEquals(1, repo.incrementCredentialFailureCount())
        assertEquals(2, repo.incrementCredentialFailureCount())
        assertEquals(2, repo.getCredentialFailureCount())
    }

    @Test
    fun `reset sets count back to zero`() {
        val repo = buildRepository()
        repo.incrementCredentialFailureCount()
        repo.incrementCredentialFailureCount()

        repo.resetCredentialFailureCount()

        assertEquals(0, repo.getCredentialFailureCount())
    }

    @Test
    fun `userExists delegates to the DAO`() = runTest {
        buildRepository()
        // userExists moved to UserRepository with the account split; the check is kept here.
        val repo = UserRepository(userDao, CaptureStateRepository())
        coEvery { userDao.userExists() } returns false

        assertFalse(repo.userExists())

        coEvery { userDao.userExists() } returns true

        assertTrue(repo.userExists())
    }
}
