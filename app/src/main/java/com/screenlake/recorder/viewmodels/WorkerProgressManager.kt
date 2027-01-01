package com.screenlake.recorder.viewmodels

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Progress log for upload, zip, and OCR work, shown in the stats screen. Keeps only the most
 * recent [MAX_MESSAGES] messages, one per line, each stamped with the time it was logged.
 */
class WorkerProgressManager {
    companion object {
        private val _progressUpdates = MutableStateFlow("")

        /** The log, one message per line; empty when cleared. Updated at once, from any thread. */
        val progressUpdates: StateFlow<String> = _progressUpdates.asStateFlow()
        private const val MAX_MESSAGES = 250
        private val timestampFormatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        private val messages = ArrayDeque<String>()

        fun updateProgress(message: String) {
            synchronized(messages) {
                val timestamp = timestampFormatter.format(Date())
                messages.addLast("[$timestamp] $message")
                while (messages.size > MAX_MESSAGES) {
                    messages.removeFirst()
                }
                _progressUpdates.value = messages.joinToString("\n")
            }
        }

        fun clear() {
            synchronized(messages) {
                messages.clear()
                _progressUpdates.value = ""
            }
        }
    }
}
