package com.screenlake.recorder.services.util

import android.view.accessibility.AccessibilityEvent
import com.screenlake.data.database.entity.AccessibilityEventEntity
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.enums.BehavioralEvents
import com.screenlake.data.model.receivedJson
import com.screenlake.recorder.utilities.TimeUtility
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import timber.log.Timber

/**
 * Utility object for AccessibilityEvent-related functions.
 */
object AccessibilityEventUtils {
    fun convertEventToString(event: AccessibilityEvent): String {
        // Convert event to string and clean up formatting
        val eventString = event.toString().replace(';', ',')
        val keyValuePairs = eventString.split(",").toTypedArray()
        val jsonStringBuilder = StringBuilder("{")

        // Build a proper JSON string from key-value pairs
        for (pair in keyValuePairs) {
            val parts = pair.split(":").map { it.trim() }
            if (parts.size == 2) {
                val key = parts[0]
                val value = parts[1]
                jsonStringBuilder.append("\"").append(key).append("\":\"").append(value).append("\",")
            }
        }

        // Remove the trailing comma and close the JSON object
        if (jsonStringBuilder.isNotEmpty()) {
            jsonStringBuilder.deleteCharAt(jsonStringBuilder.length - 1)
        }
        return jsonStringBuilder.append("}").toString()
    }

    fun convertStringToAccessibilityEvent(
        eventString: String,
        eventType: BehavioralEvents,
        user: UserEntity?,
        sessionId: String,
        intervalId: String
    ): AccessibilityEventEntity? {
        val jsonString = eventString.replace(';', ',')
        val epoch = TimeUtility.getCurrentTimestampEpochMillis()
        return try {
            parseEventFields(jsonString)?.apply {
                this.behavorType = eventType
                this.eventTime = epoch
                this.user = user?.emailHash
                this.accessibilitySessionId = sessionId
                this.appIntervalId = intervalId
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to convert string to AccessibilityEvent")
            null
        }
    }

    /**
     * Reads the eight event keys the app keeps into a new entity, with Gson's rules from before
     * AC-1557 step 4.5 (pinned in JsonParsingPinTest): a key that is missing or null keeps the
     * entity's default, a repeated key keeps its last value, quoted numbers and booleans are read
     * as values, and a boolean string other than "true" reads as false. Null for an empty string;
     * throws when a value cannot be read, which drops the event.
     */
    private fun parseEventFields(jsonString: String): AccessibilityEventEntity? {
        if (jsonString.isBlank()) return null
        val fields = receivedJson.parseToJsonElement(jsonString).jsonObject

        fun value(key: String): JsonPrimitive? = when (val element = fields[key]) {
            null, JsonNull -> null
            is JsonPrimitive -> element
            else -> throw IllegalArgumentException("$key is not a single value")
        }
        fun string(key: String) = value(key)?.content
        fun boolean(key: String) = value(key)?.let { it.booleanOrNull ?: it.content.equals("true", ignoreCase = true) }
        fun int(key: String) = value(key)?.let { it.content.toIntOrNull() ?: wholeNumber(it.content) }

        return AccessibilityEventEntity().apply {
            string("PackageName")?.let { packageName = it }
            string("ClassName")?.let { className = it }
            string("Text")?.let { text = it }
            string("ContentDescription")?.let { contentDescription = it }
            boolean("Password")?.let { password = it }
            boolean("IsFocused")?.let { isFocused = it }
            int("ScrollDeltaX")?.let { scrollDeltaX = it }
            int("ScrollDeltaY")?.let { scrollDeltaY = it }
        }
    }

    /** "5.0" reads as 5, as Gson read it; anything else that is not an Int throws. */
    private fun wholeNumber(content: String): Int {
        val number = content.toDouble()
        val whole = number.toInt()
        require(whole.toDouble() == number) { "$content is not a whole number" }
        return whole
    }
}
