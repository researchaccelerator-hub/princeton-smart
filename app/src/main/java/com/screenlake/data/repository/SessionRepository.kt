package com.screenlake.data.repository

import com.screenlake.data.database.dao.AppSegmentDao
import com.screenlake.data.database.dao.ScreenshotDao
import com.screenlake.data.database.dao.SessionDao
import com.screenlake.data.database.entity.AppSegmentEntity
import com.screenlake.data.database.entity.SessionEntity
import com.screenlake.data.database.entity.SessionTempEntity
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.recorder.constants.CaptureSettings
import com.screenlake.recorder.constants.ConstantSettings.SCREENSHOT_MAPPING
import com.screenlake.recorder.constants.ResearchConfig
import com.screenlake.recorder.screenshot.DataTransformation
import com.screenlake.recorder.services.ScreenshotService
import com.screenlake.recorder.utilities.TimeUtility
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Recording sessions and the app segments cut from their screenshots, waiting to be zipped and
 * uploaded. Split out of GeneralOperationsRepository (AC-1564) with no change in behavior.
 */
interface SessionRepository {

    /** The session being recorded. ScreenshotService replaces it when a session starts. */
    var currentSession: SessionTempEntity

    /** Fills in [currentSession]'s end, duration, ids, counts and [stopReason]. Does not save it. */
    suspend fun buildCurrentSession(localFPS: Double, stopReason: String = "UNKNOWN")

    /** Inserts a new row each time, even for a session already saved. */
    suspend fun saveSession(sessionTemp: SessionTempEntity)

    /**
     * Cuts app segments for every session whose screenshots have none yet, saves them, and points
     * each screenshot at its segment. Also resets the capture interval to the study default.
     */
    suspend fun saveAllSessionSegments()

    suspend fun getSessions(): List<SessionEntity>

    suspend fun getSessionsById(sessionIds: List<String>): List<SessionEntity>?

    suspend fun getAppSegmentsBySessionId(sessionIds: List<String>): List<AppSegmentEntity>

    fun deleteSessions(ids: List<String>)

    fun deleteSessionsId(ids: List<Int>)

    fun deleteAppSegments(appSegmentIds: List<String>)

    /** Empties both the session and the app segment tables. */
    suspend fun deleteAll()
}

@Singleton
class RoomSessionRepository @Inject constructor(
    private val sessionDao: SessionDao,
    private val appSegmentDao: AppSegmentDao,
    private val screenshotDao: ScreenshotDao,
    private val captureState: CaptureStateRepository
) : SessionRepository {

    override var currentSession = SessionTempEntity()

    private val framesPerSecondConst: Double = ScreenshotService.framesPerSecondConst

    override suspend fun buildCurrentSession(localFPS: Double, stopReason: String) {
        val lastActiveTime = sessionDao.getMostRecentSingle()?.sessionEndEpoch
        val time = TimeUtility.getCurrentTimestamp()
        currentSession.user = captureState.user.emailHash
        currentSession.sessionEnd = time.toInstant()
        currentSession.sessionCountPerDay = getSessionCount(TimeUtility.getCurrentTimestampDefaultTimezone()) + 1
        currentSession.secondsSinceLastActive =
            (currentSession.sessionStart?.toEpochMilli() ?: 0L) - (lastActiveTime ?: time.toInstant().toEpochMilli())

        if ((currentSession.secondsSinceLastActive ?: 0L) <= 0L) currentSession.secondsSinceLastActive = 0L

        currentSession.sessionId = captureState.sessionId
        currentSession.tenantId = UserEntity.TENANT_ID
        currentSession.panelId = UserEntity.PANEL_ID
        currentSession.fps = CaptureSettings.sessionFps(
            ResearchConfig.SCREENSHOTS_ENABLED,
            checkNotNull(SCREENSHOT_MAPPING[framesPerSecondConst]) {
                "No screenshot interval for $framesPerSecondConst fps in SCREENSHOT_MAPPING"
            }
        )
        if (currentSession.sessionId.isNullOrEmpty()) {
            currentSession.sessionId = captureState.sessionId
        }

        currentSession.stopReason = stopReason

        currentSession.sessionDuration =
            (currentSession.sessionEnd?.toEpochMilli() ?: 0L) - (currentSession.sessionStart?.toEpochMilli() ?: 0L)
    }

    override suspend fun saveSession(sessionTemp: SessionTempEntity) {
        sessionDao.saveSession(sessionTemp.toSession())
    }

    override suspend fun saveAllSessionSegments() {
        val sessionIds = screenshotDao.getAllSessionsWithoutAppSegments()

        for (sessionId in sessionIds) {
            if (sessionId.isNotEmpty()) {
                val screenshots = screenshotDao.getScreenshotsBySessionId(sessionId)
                DataTransformation.getAppSegmentData(screenshots).takeIf {
                    it?.appSegments?.isNotEmpty() == true
                }?.let { segmented ->
                    segmented.appSegments.forEach { appSegmentDao.save(it) }
                    segmented.screenshots.forEach { screenshotDao.insertScreenshot(it) }
                }
            }
        }

        captureState.setScreenshotInterval(SCREENSHOT_MAPPING[framesPerSecondConst])
    }

    override suspend fun getSessions(): List<SessionEntity> = sessionDao.getMostRecent()

    override suspend fun getSessionsById(sessionIds: List<String>): List<SessionEntity>? =
        sessionDao.getSessionByIds(sessionIds)

    override suspend fun getAppSegmentsBySessionId(sessionIds: List<String>): List<AppSegmentEntity> =
        appSegmentDao.getAppSegmentsBySessionId(sessionIds)

    override fun deleteSessions(ids: List<String>) {
        sessionDao.deleteSessions(ids)
    }

    override fun deleteSessionsId(ids: List<Int>) {
        sessionDao.deleteSessionsId(ids)
    }

    override fun deleteAppSegments(appSegmentIds: List<String>) {
        appSegmentDao.deleteAppSegments(appSegmentIds)
    }

    override suspend fun deleteAll() {
        sessionDao.nukeTable()
        appSegmentDao.nukeTable()
    }

    // Sessions already saved today, counted from midnight in the device's time zone.
    private suspend fun getSessionCount(time: Date): Int =
        sessionDao.getCountByDay(TimeUtility.getStartOfDay(time), time.toInstant().toString())
}
