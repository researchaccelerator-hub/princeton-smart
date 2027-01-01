package com.screenlake.data.repository

import com.screenlake.data.database.dao.PackageEventDao
import com.screenlake.data.database.dao.RestrictedAppDao
import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.database.entity.PackageEventEntity
import com.screenlake.data.enums.PackageEventType
import com.screenlake.recorder.constants.ConstantSettings.RESTRICTED_APPS
import com.screenlake.recorder.constants.ResearchConfig
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App install, update and removal events waiting to be zipped and uploaded. Split out of
 * GeneralOperationsRepository (AC-1564).
 */
interface PackageEventRepository {

    /**
     * Stores the event unless no participant is enrolled, the package is restricted, or the
     * study logs package events only while the accessibility service is running and it is not.
     */
    suspend fun record(
        packageName: String,
        appName: String?,
        eventType: PackageEventType,
        eventTime: Long,
        isReplacing: Boolean
    )

    suspend fun isPackageRestricted(packageName: String): Boolean

    /** The next batch of stored events (at most [BATCH_SIZE]) to zip. */
    suspend fun getPending(): List<PackageEventEntity>

    suspend fun delete(ids: List<Int>)

    suspend fun deleteAll()

    companion object {
        const val BATCH_SIZE = 500
    }
}

@Singleton
class RoomPackageEventRepository @Inject constructor(
    private val packageEventDao: PackageEventDao,
    private val userDao: UserDao,
    private val restrictedAppDao: RestrictedAppDao,
    private val accessibilityEvents: AccessibilityEventRepository,
    private val participantData: ParticipantDataGate
) : PackageEventRepository {

    override suspend fun record(
        packageName: String,
        appName: String?,
        eventType: PackageEventType,
        eventTime: Long,
        isReplacing: Boolean
    ) {
        // A writer of participant data: dropped during a sign-out (see ParticipantDataGate).
        participantData.shared { recordNow(packageName, appName, eventType, eventTime, isReplacing) }
    }

    private suspend fun recordNow(
        packageName: String,
        appName: String?,
        eventType: PackageEventType,
        eventTime: Long,
        isReplacing: Boolean
    ) {
        if (!userDao.userExists()) return
        if (isPackageRestricted(packageName)) return
        if (ResearchConfig.LOG_PACKAGE_EVENTS_SESSION_ONLY && !accessibilityEvents.isSessionActive()) return

        val user = userDao.getUser()
        packageEventDao.save(
            PackageEventEntity(
                user = user.emailHash,
                packageName = packageName,
                appName = appName,
                eventType = eventType.name,
                eventTime = eventTime,
                isReplacing = isReplacing
            )
        )
    }

    override suspend fun isPackageRestricted(packageName: String): Boolean {
        if (ResearchConfig.ALLOWED_APPS_OVERRIDE.contains(packageName)) return false

        if (RESTRICTED_APPS.contains(packageName) || ResearchConfig.ADDITIONAL_BLOCKED_APPS.contains(packageName)) {
            return true
        }

        return restrictedAppDao.getRestrictedAppByPackageName(packageName).any { it.isUserRestricted }
    }

    override suspend fun getPending(): List<PackageEventEntity> =
        packageEventDao.getAllPackageEvents(PackageEventRepository.BATCH_SIZE)

    override suspend fun delete(ids: List<Int>) {
        packageEventDao.deletePackageEvents(ids)
    }

    override suspend fun deleteAll() {
        packageEventDao.nukeTable()
    }
}
