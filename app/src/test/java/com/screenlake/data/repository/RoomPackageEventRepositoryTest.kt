package com.screenlake.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.screenlake.data.database.dao.AccessibilityEventDao
import com.screenlake.data.database.dao.PackageEventDao
import com.screenlake.data.database.dao.RestrictedAppDao
import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.database.entity.RestrictedAppPersistentEntity
import com.screenlake.data.enums.PackageEventType
import com.screenlake.recorder.constants.ResearchConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomPackageEventRepositoryTest {

    private val participantData = ParticipantDataGate()

    private lateinit var userDao: UserDao
    private lateinit var restrictedAppDao: RestrictedAppDao
    private lateinit var packageEventDao: PackageEventDao

    private lateinit var accessibilityEvents: RoomAccessibilityEventRepository

    private fun buildRepository(): RoomPackageEventRepository {
        val context: Context = ApplicationProvider.getApplicationContext()
        userDao = mockk(relaxed = true)
        restrictedAppDao = mockk(relaxed = true)
        packageEventDao = mockk(relaxed = true)
        // Real implementation: the session-only check reads its SharedPreferences flag.
        accessibilityEvents = RoomAccessibilityEventRepository(
            context,
            mockk<AccessibilityEventDao>(relaxed = true),
            CoroutineScope(Dispatchers.Unconfined),
            Dispatchers.Unconfined,
            ParticipantDataGate(),
            CaptureStateRepository(),
            mockk(relaxed = true)
        )
        return RoomPackageEventRepository(
            packageEventDao,
            userDao,
            restrictedAppDao,
            accessibilityEvents,
            participantData
        )
    }

    @After
    fun tearDown() {
        unmockkObject(ResearchConfig)
    }

    @Test
    fun `a package event during a sign-out is dropped`() = runTest {
        val repo = buildRepository()
        coEvery { userDao.userExists() } returns true
        participantData.beginChange()

        repo.record("com.example.chat", "Chat", PackageEventType.INSTALLED, 1L, isReplacing = false)
        coVerify(exactly = 0) { packageEventDao.save(any()) }

        // The same event once the sign-out has ended is recorded.
        participantData.endChange()
        repo.record("com.example.chat", "Chat", PackageEventType.INSTALLED, 1L, isReplacing = false)
        coVerify(exactly = 1) { packageEventDao.save(any()) }
    }

    @Test
    fun `record does nothing when no user is enrolled`() = runTest {
        val repo = buildRepository()
        coEvery { userDao.userExists() } returns false

        repo.record("com.example.app", "Example", PackageEventType.INSTALLED, 1000L, false)

        coVerify(exactly = 0) { packageEventDao.save(any()) }
    }

    @Test
    fun `record skips a package on the system restricted list`() = runTest {
        val repo = buildRepository()
        coEvery { userDao.userExists() } returns true

        // "com.android.settings" is a real, hardcoded entry in ConstantSettings.RESTRICTED_APPS.
        repo.record("com.android.settings", "Settings", PackageEventType.INSTALLED, 1000L, false)

        coVerify(exactly = 0) { packageEventDao.save(any()) }
    }

    @Test
    fun `record skips a package on the study's additional block list`() = runTest {
        val repo = buildRepository()
        coEvery { userDao.userExists() } returns true
        mockkObject(ResearchConfig)
        every { ResearchConfig.ADDITIONAL_BLOCKED_APPS } returns listOf("com.study.internal")

        repo.record("com.study.internal", "Internal", PackageEventType.INSTALLED, 1000L, false)

        coVerify(exactly = 0) { packageEventDao.save(any()) }
    }

    @Test
    fun `record logs a package on the system list when allow-overridden`() = runTest {
        val repo = buildRepository()
        coEvery { userDao.userExists() } returns true
        coEvery { userDao.getUser() } returns com.screenlake.data.database.entity.UserEntity(emailHash = "hash123")
        mockkObject(ResearchConfig)
        every { ResearchConfig.ALLOWED_APPS_OVERRIDE } returns listOf("com.android.settings")

        repo.record("com.android.settings", "Settings", PackageEventType.INSTALLED, 1000L, false)

        coVerify(exactly = 1) { packageEventDao.save(any()) }
    }

    @Test
    fun `record skips a package the participant has user-restricted`() = runTest {
        val repo = buildRepository()
        coEvery { userDao.userExists() } returns true
        coEvery { restrictedAppDao.getRestrictedAppByPackageName("com.example.app") } returns listOf(
            RestrictedAppPersistentEntity(appName = "Example", packageName = "com.example.app", isUserRestricted = true)
        )

        repo.record("com.example.app", "Example", PackageEventType.INSTALLED, 1000L, false)

        coVerify(exactly = 0) { packageEventDao.save(any()) }
    }

    @Test
    fun `record skips outside an active session when session-only mode is enabled`() = runTest {
        val repo = buildRepository()
        coEvery { userDao.userExists() } returns true
        mockkObject(ResearchConfig)
        every { ResearchConfig.LOG_PACKAGE_EVENTS_SESSION_ONLY } returns true
        // isSessionActive() defaults to false until markSessionActive()
        // is called, so simply not calling it here represents "outside a session".

        repo.record("com.example.app", "Example", PackageEventType.INSTALLED, 1000L, false)

        coVerify(exactly = 0) { packageEventDao.save(any()) }
    }

    @Test
    fun `record logs inside an active session when session-only mode is enabled`() = runTest {
        val repo = buildRepository()
        coEvery { userDao.userExists() } returns true
        coEvery { userDao.getUser() } returns com.screenlake.data.database.entity.UserEntity(emailHash = "hash123")
        mockkObject(ResearchConfig)
        every { ResearchConfig.LOG_PACKAGE_EVENTS_SESSION_ONLY } returns true
        accessibilityEvents.markSessionActive()

        repo.record("com.example.app", "Example", PackageEventType.INSTALLED, 1000L, false)

        coVerify(exactly = 1) { packageEventDao.save(any()) }
    }

    @Test
    fun `record saves the expected entity fields`() = runTest {
        val repo = buildRepository()
        coEvery { userDao.userExists() } returns true
        coEvery { userDao.getUser() } returns com.screenlake.data.database.entity.UserEntity(emailHash = "hash123")
        val saved = slot<com.screenlake.data.database.entity.PackageEventEntity>()
        coEvery { packageEventDao.save(capture(saved)) } returns Unit

        repo.record("com.example.app", "Example App", PackageEventType.REPLACED, 1234L, true)

        assertEquals("hash123", saved.captured.user)
        assertEquals("com.example.app", saved.captured.packageName)
        assertEquals("Example App", saved.captured.appName)
        assertEquals("REPLACED", saved.captured.eventType)
        assertEquals(1234L, saved.captured.eventTime)
        assertEquals(true, saved.captured.isReplacing)
    }

    @Test
    fun `isPackageRestricted is false for an unlisted package with no overrides`() = runTest {
        val repo = buildRepository()
        coEvery { restrictedAppDao.getRestrictedAppByPackageName("com.example.unrestricted") } returns emptyList()

        assertFalse(repo.isPackageRestricted("com.example.unrestricted"))
    }
}
