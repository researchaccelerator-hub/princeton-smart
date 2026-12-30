package com.screenlake.data.repository

import com.screenlake.data.database.dao.LogEventDao
import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.database.entity.LogEventEntity
import com.screenlake.di.ApplicationScope
import com.screenlake.di.IoDispatcher
import com.screenlake.recorder.utilities.silence
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The app's event log (log_event_table): rows written for diagnostics and uploaded with the
 * participant's data. Split out of GeneralOperationsRepository (AC-1564).
 */
interface LogRepository {

    /** Writes a log row for the signed-in participant. Never throws. */
    suspend fun saveLog(event: String, msg: String = "")

    /**
     * Like [saveLog], for background events (boot, shutdown) that can run in a fresh process
     * before any screen has set [AmplifyRepository.email]. Falls back to the stored user, and
     * still logs the event when no user is stored.
     */
    suspend fun saveLogForStoredUser(event: String, msg: String = "")

    /**
     * Writes a log row without making the caller wait, for callers that are not in a coroutine
     * or must not block. Runs on the app scope, so the write finishes even if the caller (a
     * service, receiver or worker) is destroyed first.
     */
    fun saveLogInBackground(event: String, msg: String = "")

    /** Newest first. */
    suspend fun getLogs(limit: Int, offset: Int): List<LogEventEntity>

    suspend fun logCount(): Int

    fun deleteLogEvents(ids: List<Int>)
}

@Singleton
class RoomLogRepository @Inject constructor(
    private val logEventDao: LogEventDao,
    private val userDao: UserDao,
    private val amplifyRepository: AmplifyRepository,
    @ApplicationScope private val appScope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : LogRepository {

    override suspend fun saveLog(event: String, msg: String) = silence {
        logEventDao.saveException(
            LogEventEntity(event, msg, amplifyRepository.email)
        )
    }

    override suspend fun saveLogForStoredUser(event: String, msg: String) = silence {
        val email = amplifyRepository.email.ifBlank {
            runCatching { userDao.getUser().email }.getOrNull().orEmpty()
        }
        logEventDao.saveException(LogEventEntity(event, msg, email))
    }

    override fun saveLogInBackground(event: String, msg: String) {
        appScope.launch(ioDispatcher) { saveLog(event, msg) }
    }

    override suspend fun getLogs(limit: Int, offset: Int): List<LogEventEntity> =
        logEventDao.getLogsFrom(limit = limit, offset = offset)

    override suspend fun logCount(): Int = logEventDao.logCount()

    override fun deleteLogEvents(ids: List<Int>) {
        logEventDao.deleteLogEvents(ids)
    }
}
