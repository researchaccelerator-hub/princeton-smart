package com.screenlake.data.repository

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Participant settings that persist on the phone (AC-1564, step 4.3).
 *
 * The only setting a participant can change today is the battery optimization switch on the
 * Stats screen. The upload, capture-rate and payment preferences in `preference.xml` are hidden,
 * and the study config ([com.screenlake.recorder.constants.ResearchConfig]) decides those values.
 */
interface SettingsRepository {

    /** The Stats screen's battery optimization switch. False until the participant turns it on. */
    suspend fun isBatteryOptimizationDisabled(): Boolean

    suspend fun setBatteryOptimizationDisabled(disabled: Boolean)
}

// One DataStore instance per file per process: this must stay the only delegate for "settings".
private val Context.settingsDataStore by preferencesDataStore(name = DataStoreSettingsRepository.FILE_NAME)

/**
 * Reads and writes the same DataStore file and keys the app has always used, so existing values
 * carry over on upgrade with no migration.
 */
@Singleton
class DataStoreSettingsRepository @Inject constructor(@ApplicationContext private val context: Context) :
    SettingsRepository {

    private val batteryOptimizationDisabledKey = booleanPreferencesKey(BATTERY_OPTIMIZATION_DISABLED_KEY)

    override suspend fun isBatteryOptimizationDisabled(): Boolean =
        context.settingsDataStore.data.first()[batteryOptimizationDisabledKey] ?: false

    override suspend fun setBatteryOptimizationDisabled(disabled: Boolean) {
        context.settingsDataStore.edit { it[batteryOptimizationDisabledKey] = disabled }
    }

    companion object {
        // Changing either name loses every participant's stored value on upgrade.
        @VisibleForTesting
        internal const val FILE_NAME = "settings"

        @VisibleForTesting
        internal const val BATTERY_OPTIMIZATION_DISABLED_KEY = "battery_optimization_disabled"
    }
}
