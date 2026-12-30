package com.screenlake.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.screenlake.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DataStoreSettingsRepositoryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // The DataStore instance is process-wide, so the starting value depends on test order.
    private val repository = DataStoreSettingsRepository(context, appScope)

    @After
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun `battery optimization reads back what was stored`() = runBlocking {
        repository.setBatteryOptimizationDisabled(true).join()
        assertTrue(repository.isBatteryOptimizationDisabled())

        repository.setBatteryOptimizationDisabled(false).join()
        assertFalse(repository.isBatteryOptimizationDisabled())
    }

    @Test
    fun `saves made in quick succession land in call order`() = runBlocking {
        // A participant flicking the switch: the last position must be the one stored.
        val saves = (1..200).map { repository.setBatteryOptimizationDisabled(it % 2 == 1) }
        saves.joinAll()
        assertFalse(repository.isBatteryOptimizationDisabled())

        (1..201).map { repository.setBatteryOptimizationDisabled(it % 2 == 1) }.joinAll()
        assertTrue(repository.isBatteryOptimizationDisabled())
    }

    @Test
    fun `values are stored in the file and key earlier versions used`() {
        // Participants upgrading keep their switch only if both names are unchanged.
        assertEquals("settings", DataStoreSettingsRepository.FILE_NAME)
        assertEquals(
            context.getString(R.string.battery_optimization_disabled),
            DataStoreSettingsRepository.BATTERY_OPTIMIZATION_DISABLED_KEY
        )
    }
}
