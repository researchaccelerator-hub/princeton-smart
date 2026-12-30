package com.screenlake.data.repository

import android.content.Context
import com.screenlake.data.database.dao.AccessibilityEventDao
import com.screenlake.data.database.entity.AccessibilityEventEntity
import com.screenlake.di.ApplicationScope
import com.screenlake.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Accessibility events waiting to be zipped and uploaded, and whether the accessibility service
 * is currently running. Split out of GeneralOperationsRepository (AC-1564).
 */
interface AccessibilityEventRepository {

    /** Writes on the application scope and returns at once, so it can be called from any thread. */
    fun save(event: AccessibilityEventEntity)

    /** Writes synchronously: call it off the main thread. */
    fun saveAll(events: List<AccessibilityEventEntity>)

    /** The next batch of stored events (at most [BATCH_SIZE]) to zip. */
    suspend fun getPending(): List<AccessibilityEventEntity>

    suspend fun delete(ids: List<Int>)

    suspend fun deleteAll()

    // The service's running state is kept on disk so it survives a process restart.
    fun markSessionActive()

    fun markSessionInactive()

    fun isSessionActive(): Boolean

    companion object {
        const val BATCH_SIZE = 500
    }
}

@Singleton
class RoomAccessibilityEventRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val accessibilityEventDao: AccessibilityEventDao,
    @ApplicationScope private val appScope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : AccessibilityEventRepository {

    override fun save(event: AccessibilityEventEntity) {
        appScope.launch(ioDispatcher) { accessibilityEventDao.save(event) }
    }

    override fun saveAll(events: List<AccessibilityEventEntity>) {
        accessibilityEventDao.save(events)
    }

    override suspend fun getPending(): List<AccessibilityEventEntity> =
        accessibilityEventDao.getAllAccessibilityEvents(AccessibilityEventRepository.BATCH_SIZE)

    override suspend fun delete(ids: List<Int>) {
        accessibilityEventDao.deleteAccessibilityEvents(ids)
    }

    override suspend fun deleteAll() {
        accessibilityEventDao.deleteAccessibilityEvents()
    }

    override fun markSessionActive() = setSessionActive(true)

    override fun markSessionInactive() = setSessionActive(false)

    override fun isSessionActive(): Boolean = prefs().getBoolean(SESSION_ACTIVE_KEY, false)

    private fun setSessionActive(active: Boolean) {
        prefs().edit().putBoolean(SESSION_ACTIVE_KEY, active).apply()
    }

    private fun prefs() = context.getSharedPreferences(SESSION_STATE_PREFS, Context.MODE_PRIVATE)

    private companion object {
        // Unchanged from GeneralOperationsRepository, so the stored state carries over on upgrade.
        const val SESSION_STATE_PREFS = "accessibility_session_state_prefs"
        const val SESSION_ACTIVE_KEY = "accessibility_session_active"
    }
}
