package com.screenlake.ui.register

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The background setup that ends a registration (saving the participant, their credentials and
 * the sign-in). It runs in the app's scope, so it can outlive the loading screen. A login, or
 * another registration's setup, first lets it finish or stops it, so the older setup can never
 * overwrite the newer account's credentials.
 */
@Singleton
class RegistrationSetup @Inject constructor() {

    private var current: Job? = null

    /** Starts [block] in [scope], once any earlier setup is finished or stopped. */
    fun <T> launch(scope: CoroutineScope, block: suspend () -> T): Deferred<T> = synchronized(this) {
        val previous = current
        val job = scope.async(start = CoroutineStart.LAZY) {
            previous?.let { finishOrStop(it) }
            block()
        }
        current = job
        job.invokeOnCompletion { synchronized(this) { if (current === job) current = null } }
        job.start()
        job
    }

    /**
     * Before a login touches the credentials: waits up to [timeoutMs] for a setup still running,
     * then stops it. A stopped setup makes no further writes, so the login's are the last.
     */
    suspend fun finishOrStop(timeoutMs: Long = WAIT_MS) {
        val job = synchronized(this) { current } ?: return
        finishOrStop(job, timeoutMs)
    }

    private suspend fun finishOrStop(job: Job, timeoutMs: Long = WAIT_MS) {
        if (withTimeoutOrNull(timeoutMs) { job.join() } == null) job.cancelAndJoin()
    }

    companion object {
        /** As long as the loading screen waits for setup. */
        const val WAIT_MS = 10_000L
    }
}
