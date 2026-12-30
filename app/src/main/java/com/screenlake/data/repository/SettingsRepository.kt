package com.screenlake.data.repository

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.screenlake.di.ApplicationScope
import com.screenlake.recorder.utilities.silence
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Participant settings that persist on the phone (AC-1564, step 4.3).
 *
 * The only setting a participant can change today is the battery optimization switch on the
 * Stats screen. The upload, capture-rate and payment preferences in `preference.xml` are hidden,
 * and the study config ([com.screenlake.recorder.constants.ResearchConfig]) decides those values.
 */
interface SettingsRepository {

    /**
     * The Stats screen's battery optimization switch: the stored value first, then each change.
     * False until the participant turns it on.
     */
    val batteryOptimizationDisabled: Flow<Boolean>

    suspend fun isBatteryOptimizationDisabled(): Boolean

    /**
     * Saves in the application scope, so leaving the screen that made the change cannot cancel
     * the save. Saves are applied in the order they are called. The returned job is for tests.
     */
    fun setBatteryOptimizationDisabled(disabled: Boolean): Job
}

// One DataStore instance per file per process: this must stay the only delegate for "settings".
private val Context.settingsDataStore by preferencesDataStore(name = DataStoreSettingsRepository.FILE_NAME)

/**
 * Reads and writes the same DataStore file and keys the app has always used, so existing values
 * carry over on upgrade with no migration.
 */
@Singleton
class DataStoreSettingsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    @ApplicationScope private val appScope: CoroutineScope
) : SettingsRepository {

    private val batteryOptimizationDisabledKey = booleanPreferencesKey(BATTERY_OPTIMIZATION_DISABLED_KEY)

    // Mutex waiters resume first in, first out. Starting each save undispatched reaches the lock
    // on the caller's thread, so saves queue in call order and an older one cannot land last.
    private val writeLock = Mutex()

    override val batteryOptimizationDisabled: Flow<Boolean> = context.settingsDataStore.data
        .map { it[batteryOptimizationDisabledKey] ?: false }
        .distinctUntilChanged()

    override suspend fun isBatteryOptimizationDisabled(): Boolean = batteryOptimizationDisabled.first()

    override fun setBatteryOptimizationDisabled(disabled: Boolean): Job =
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            writeLock.withLock {
                silence { context.settingsDataStore.edit { it[batteryOptimizationDisabledKey] = disabled } }
            }
        }

    companion object {
        // Changing either name loses every participant's stored value on upgrade.
        @VisibleForTesting
        internal const val FILE_NAME = "settings"

        @VisibleForTesting
        internal const val BATTERY_OPTIMIZATION_DISABLED_KEY = "battery_optimization_disabled"
    }
}
