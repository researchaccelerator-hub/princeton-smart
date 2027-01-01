package com.screenlake.recorder.behavior

import android.view.accessibility.AccessibilityNodeInfo
import com.screenlake.data.database.entity.AccessibilityEventEntity
import com.screenlake.data.repository.AccessibilityEventRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.recorder.behavior.behaviors.handlers.AllTextHandler
import com.screenlake.recorder.behavior.behaviors.handlers.EventHandler
import com.screenlake.recorder.behavior.behaviors.handlers.SelectedEventHandler
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TrackingManager @Inject constructor(
    accessibilityEventRepository: AccessibilityEventRepository,
    captureState: CaptureStateRepository
) {
    // List of event handlers
    private var eventHandlers: MutableList<EventHandler> = ArrayList()

    // Handle the accessibility event
    fun handleAccessibilityEvent(event: AccessibilityEventEntity) {
        // Iterate through each event handler and pass the event
        for (handler in eventHandlers) {
            if (handler.canHandleEvent(event)) {
                handler.handleEvent(event)
            }
        }
    }

    // Handle the screen's node tree; [generation] as in EventHandler.handleEvent.
    fun handleAccessibilityNode(event: AccessibilityNodeInfo, generation: Long? = null) {
        // Iterate through each event handler and pass the event
        for (handler in eventHandlers) {
            if (handler.canHandleEvent(event)) {
                handler.handleEvent(event, generation)
            }
        }
    }

    // Constructor
    init {
        // Initialize eventHandlers with appropriate event handler instances
        eventHandlers.add(SelectedEventHandler(accessibilityEventRepository, captureState))
        AllTextHandler(accessibilityEventRepository, captureState).let { eventHandlers.add(it) }
        // Add more event handlers as needed
    }
}

// Additional event handlers and event-specific logic can be added similarly
