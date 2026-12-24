package com.screenlake.recorder.services

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.screenlake.testutil.LiveDataTestSupport
import dagger.hilt.internal.GeneratedComponentManager
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Stands in for the Hilt application so the receiver's injection step finds a no-op injector. */
class HiltTestApplication :
    Application(),
    GeneratedComponentManager<Any> {
    override fun generatedComponent(): Any = mockk<ScreenStateReceiver_GeneratedInjector>(relaxed = true)
}

/**
 * The screen-off gate: one screen-off callback per unlock. This is what ends a session when the
 * screen turns off (the service finalizes the session in onScreenOff) and what starts the next
 * one when the user unlocks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = HiltTestApplication::class)
class ScreenStateReceiverCharacterizationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val events = mutableListOf<String>()
    private var savedGate: Boolean? = null

    private val callback = object : ScreenStateReceiver.ScreenStateCallback {
        override fun onScreenOn() {
            events += "on"
        }
        override fun onScreenOff() {
            events += "off"
        }
        override fun onScreenUnlocked() {
            events += "unlocked"
        }
    }

    @Before
    fun setUp() {
        LiveDataTestSupport.runTasksImmediately()
        LiveDataTestSupport.clearPendingPost(ScreenshotService.isActionScreenOff)
        savedGate = ScreenshotService.isActionScreenOff.value
    }

    @After
    fun tearDown() {
        ScreenshotService.isActionScreenOff.value = savedGate
        LiveDataTestSupport.restoreExecutor()
    }

    private fun send(action: String) = ScreenStateReceiver(callback).onReceive(context, Intent(action))

    @Test
    fun `the first screen off after an unlock ends the session and later ones are ignored`() {
        ScreenshotService.isActionScreenOff.value = true

        send(Intent.ACTION_SCREEN_OFF)
        send(Intent.ACTION_SCREEN_OFF)

        assertEquals(listOf("off"), events)
        assertEquals(false, ScreenshotService.isActionScreenOff.value)
    }

    @Test
    fun `screen off is ignored when the gate was never armed`() {
        ScreenshotService.isActionScreenOff.value = null

        send(Intent.ACTION_SCREEN_OFF)

        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `unlock starts the next session and rearms the gate`() {
        ScreenshotService.isActionScreenOff.value = false

        send(Intent.ACTION_USER_PRESENT)
        send(Intent.ACTION_SCREEN_OFF)

        assertEquals(listOf("unlocked", "off"), events)
    }

    @Test
    fun `screen on does not touch the gate`() {
        ScreenshotService.isActionScreenOff.value = false

        send(Intent.ACTION_SCREEN_ON)
        send(Intent.ACTION_SCREEN_OFF)

        assertEquals(listOf("on"), events)
        assertEquals(false, ScreenshotService.isActionScreenOff.value)
    }

    @Test
    fun `an unrelated action does nothing`() {
        ScreenshotService.isActionScreenOff.value = true

        send(Intent.ACTION_BATTERY_LOW)

        assertEquals(emptyList<String>(), events)
        assertEquals(true, ScreenshotService.isActionScreenOff.value)
    }
}
