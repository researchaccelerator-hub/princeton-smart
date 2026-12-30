package com.screenlake.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.screenlake.R
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DataStoreSettingsRepositoryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `battery optimization reads back what was stored`() = runBlocking {
        // The DataStore instance is process-wide, so the starting value depends on test order.
        val repository = DataStoreSettingsRepository(context)

        repository.setBatteryOptimizationDisabled(true)
        assertTrue(repository.isBatteryOptimizationDisabled())

        repository.setBatteryOptimizationDisabled(false)
        assertFalse(repository.isBatteryOptimizationDisabled())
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
