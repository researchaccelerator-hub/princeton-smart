package com.screenlake.data.repository

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps writers of participant data and account changes (sign-outs) apart, like a read-write lock.
 *
 * - A writer (accessibility events, the zip and upload workers) runs inside [shared]. Any number
 *   can run at once. While an account change is in progress, [shared] refuses and the writer
 *   skips its work.
 * - An account change (the manual sign-out, or the forced one after repeated credential failures)
 *   calls [beginChange]. From then on no writer starts. It waits with [awaitWriters] until the
 *   writers already running have finished, does its data step, and calls [endChange]. Only one
 *   change runs at a time: a second [beginChange] is refused, so the two sign-outs never overlap.
 *
 * While a sign-out is unfinished ([AccountRepository.isSignOutUnfinished]: its cloud answer is not
 * known yet, or the signed-out user is still to be removed), writers are refused too.
 *
 * Work queued before it is admitted (a coroutine that suspends first, say) captures [generation]
 * when it is queued and passes it to [shared] or [tryEnter]: every account change moves the
 * generation on, so work queued under the old account is refused once a change has begun, even if
 * the change has already ended when the work gets there.
 *
 * Long writers check [changing] between batches, so they stop early rather than hold up a sign-out.
 * The recording's own writes are not counted here: a sign-out stops the recording and waits for
 * them first ([CaptureStateRepository.captureIdle]).
 */
@Singleton
class ParticipantDataGate(private val cleanupPending: () -> Boolean = { false }) {

    @Inject
    constructor(@ApplicationContext context: Context) : this({ AccountRepository.isSignOutUnfinished(context) })

    private val lock = Any()
    private var changeInProgress = false
    private var activeWriters = 0
    private var generation = 0L
    private val writers = MutableStateFlow(0)

    /** How many writers are running. */
    internal val writerCount: StateFlow<Int> = writers.asStateFlow()
    private val _changing = MutableStateFlow(false)

    /** An account change is in progress: writers refuse to start and stop at their next check. */
    val changing: StateFlow<Boolean> = _changing.asStateFlow()

    /** The account generation now: moves on when an account change begins and when it ends. */
    fun generation(): Long = synchronized(lock) { generation }

    /**
     * Enters as a writer; false while an account change is in progress or a sign-out's cleanup
     * is pending, or if [expectedGeneration] (captured when the work was queued) is no longer
     * current. Pair with [exit].
     */
    fun tryEnter(expectedGeneration: Long? = null): Boolean = synchronized(lock) {
        if (changeInProgress || cleanupPending()) return false
        if (expectedGeneration != null && expectedGeneration != generation) return false
        activeWriters++
        writers.value = activeWriters
        true
    }

    fun exit() = synchronized(lock) {
        activeWriters = (activeWriters - 1).coerceAtLeast(0)
        writers.value = activeWriters
    }

    /**
     * Runs [block] as a writer of participant data, or returns null (without running it) during
     * an account change, while a sign-out's cleanup is pending, or once [expectedGeneration] is
     * no longer current.
     */
    suspend fun <T> shared(expectedGeneration: Long? = null, block: suspend () -> T): T? {
        if (!tryEnter(expectedGeneration)) return null
        try {
            return block()
        } finally {
            exit()
        }
    }

    /**
     * Starts an account change; false if one is already in progress, or if [expectedGeneration]
     * (captured when the change was decided on) is no longer current. Pair with [endChange].
     */
    fun beginChange(expectedGeneration: Long? = null): Boolean = synchronized(lock) {
        if (changeInProgress) return false
        if (expectedGeneration != null && expectedGeneration != generation) return false
        changeInProgress = true
        generation++
        _changing.value = true
        true
    }

    /** Waits, at most [timeoutMs], until no writer is running. False on timeout. */
    suspend fun awaitWriters(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { writers.first { it == 0 } } != null

    fun endChange() = synchronized(lock) {
        changeInProgress = false
        generation++
        _changing.value = false
    }

    /**
     * Runs [block] as an account change: refused ([ChangeOutcome.Busy]) if another change is in
     * progress, or ([ChangeOutcome.Stale]) if [expectedGeneration] is no longer current, and abandoned ([ChangeOutcome.TimedOut]) if the running writers do not finish in
     * [timeoutMs]. Once started, [block] runs to its end even if the caller is cancelled (a
     * worker stopped, say), up to [timeoutMs]: the change ends only after, say, the cloud
     * sign-out has answered, never while it is still pending.
     */
    suspend fun <T> exclusive(
        timeoutMs: Long,
        expectedGeneration: Long? = null,
        block: suspend () -> T
    ): ChangeOutcome<T> {
        // Checked and started under one lock, so no other change can come in between.
        synchronized(lock) {
            if (expectedGeneration != null && expectedGeneration != generation) return ChangeOutcome.Stale
            if (!beginChange()) return ChangeOutcome.Busy
        }
        try {
            if (!awaitWriters(timeoutMs)) return ChangeOutcome.TimedOut
            val result = withContext(NonCancellable) {
                withTimeoutOrNull(timeoutMs) { Finished(block()) }
            }
            return if (result == null) ChangeOutcome.TimedOut else ChangeOutcome.Done(result.value)
        } finally {
            endChange()
        }
    }

    private class Finished<T>(val value: T)

    sealed interface ChangeOutcome<out T> {
        data class Done<T>(val value: T) : ChangeOutcome<T>

        data object Busy : ChangeOutcome<Nothing>

        data object TimedOut : ChangeOutcome<Nothing>

        /** Decided on under an account that has since changed: not run. */
        data object Stale : ChangeOutcome<Nothing>
    }

    companion object {
        /** How long an account change waits for running writers (one zip batch or upload file). */
        const val WRITER_WAIT_MS = 60_000L
    }
}
