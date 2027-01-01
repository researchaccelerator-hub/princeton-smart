package com.screenlake.recorder.behavior

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.screenlake.data.repository.AccessibilityEventRepository
import com.screenlake.data.repository.CaptureStateRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TrackingManagerGenerationTest {

    @Test
    fun `screen text from a pass is saved with the generation the pass began under`() {
        val repository = mockk<AccessibilityEventRepository>(relaxed = true)
        val manager = TrackingManager(repository, CaptureStateRepository())
        val node = mockk<AccessibilityNodeInfo>(relaxed = true)
        every { node.childCount } returns 0
        every { node.text } returns "hello"
        every { node.className } returns "android.widget.TextView"
        every { node.packageName } returns "com.example.app"
        every { node.getBoundsInScreen(any()) } answers { firstArg<Rect>().set(0, 0, 10, 10) }

        manager.handleAccessibilityNode(node, generation = 7L)

        // The repository refuses it if an account change has begun since (ParticipantDataGate).
        verify(exactly = 1) { repository.save(match { it.eventType == "SCREEN_TEXT" }, 7L) }
    }
}
