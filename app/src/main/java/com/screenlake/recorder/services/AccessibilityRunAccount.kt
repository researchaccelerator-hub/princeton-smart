package com.screenlake.recorder.services

import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.ParticipantDataGate
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * What a run of TouchAccessibilityService's loop knows about the account: the participant, and
 * the gate generation it was read under. Re-read when an account change moves the generation on,
 * and each pass while no participant is signed in, so the run carries on under the next account
 * without waiting for a screen-state change.
 */
internal class AccessibilityRunAccount(
    private val gate: ParticipantDataGate,
    /**
     * The participant as last set in memory (CaptureStateRepository.signedInUser): cheap, read
     * every pass to pick up changes that are not account changes, such as an invite code.
     */
    private val current: () -> UserEntity? = { null },
    private val lookUpUser: suspend () -> UserEntity?
) {
    /** The generation this run's writes are made under (see [ParticipantDataGate.generation]). */
    var generation: Long = 0L
        private set

    var user: UserEntity? = null
        private set

    /** Reads the participant for a run queued under [queuedGeneration]. */
    suspend fun start(queuedGeneration: Long) {
        generation = queuedGeneration
        user = readUser()
    }

    /**
     * @return true when this pass may write: no account change since the last read, and a
     * participant signed in. Otherwise reads again (generation first, so a change during the
     * read is seen on the next pass), and the pass writes nothing.
     */
    suspend fun readyForPass(): Boolean {
        if (gate.generation() == generation && user != null) {
            // Same account, so only its details can have changed (an invite code entered does
            // not move the generation). Another account's row is never taken here.
            current()?.takeIf { it.email == user?.email }?.let { user = it }
            return true
        }
        generation = gate.generation()
        user = readUser()
        return false
    }

    // A failed read counts as no participant: the run idles and reads again on the next pass,
    // instead of ending until the next screen-state change.
    private suspend fun readUser(): UserEntity? = try {
        lookUpUser()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "Could not read the participant")
        null
    }
}
