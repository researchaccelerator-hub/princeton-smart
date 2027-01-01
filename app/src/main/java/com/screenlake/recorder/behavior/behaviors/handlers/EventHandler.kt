package com.screenlake.recorder.behavior.behaviors.handlers

import android.view.accessibility.AccessibilityNodeInfo
import com.screenlake.data.database.entity.AccessibilityEventEntity

interface EventHandler {
    fun canHandleEvent(event: AccessibilityEventEntity): Boolean = true

    fun handleEvent(event: AccessibilityEventEntity) {
    }

    /**
     * [generation]: the participant-data gate's generation when the caller's pass began (see
     * ParticipantDataGate.generation); writes are dropped if an account change has begun since.
     */
    fun handleEvent(event: AccessibilityNodeInfo, generation: Long? = null) {
    }

    fun canHandleEvent(event: AccessibilityNodeInfo): Boolean = false
}
