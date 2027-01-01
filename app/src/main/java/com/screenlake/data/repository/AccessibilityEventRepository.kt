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

    /**
     * Writes on the application scope and returns at once, so it can be called from any thread.
     * [expectedGeneration]: the gate's generation when the caller queued this event (see
     * [ParticipantDataGate.generation]); the event is dropped if an account change has begun since.
     */
    fun save(event: AccessibilityEventEntity, expectedGeneration: Long? = null)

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
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val participantData: ParticipantDataGate
) : AccessibilityEventRepository {

    // Both count as writers of participant data from the call, so a sign-out waits for an insert
    // already asked for, and an event during a sign-out is dropped rather than left behind.
    override fun save(event: AccessibilityEventEntity, expectedGeneration: Long?) {
        if (!participantData.tryEnter(expectedGeneration)) return
        // On completion, so the count is released even if the job is cancelled before it starts.
        appScope.launch(ioDispatcher) { accessibilityEventDao.save(event) }
            .invokeOnCompletion { participantData.exit() }
    }

    override fun saveAll(events: List<AccessibilityEventEntity>) {
        if (!participantData.tryEnter()) return
        try {
            accessibilityEventDao.save(events)
        } finally {
            participantData.exit()
        }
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
