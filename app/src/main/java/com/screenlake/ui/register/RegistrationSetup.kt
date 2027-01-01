package com.screenlake.ui.register

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The background setup that ends a registration (saving the participant, their credentials and
 * the sign-in). It runs in the app's scope, so it can outlive the loading screen. A login, or
 * another registration's setup, first lets it finish or stops it, so the older setup can never
 * overwrite the newer account's credentials.
 */
@Singleton
class RegistrationSetup @Inject constructor() {

    /** Every setup not yet stopped, in the order started. Guarded by this. */
    private val outstanding = mutableListOf<Job>()

    /** Starts [block] in [scope], once every earlier setup is finished or stopped. */
    fun <T> launch(scope: CoroutineScope, block: suspend () -> T): Deferred<T> = synchronized(this) {
        val earlier = outstanding.toList()
        val job = scope.async(start = CoroutineStart.LAZY) {
            finishOrStop(earlier, WAIT_MS)
            block()
        }
        outstanding += job
        // Removed only once the job has really stopped (completion comes after a cancelled job
        // has finished unwinding), so cancelling a queued setup never hides an earlier one.
        job.invokeOnCompletion { synchronized(this) { outstanding.remove(job) } }
        job.start()
        job
    }

    /**
     * Before a login touches the credentials: waits up to [timeoutMs] for every setup still
     * running, then stops those left. A stopped setup makes no further writes, so the login's
     * are the last.
     */
    suspend fun finishOrStop(timeoutMs: Long = WAIT_MS) {
        finishOrStop(synchronized(this) { outstanding.toList() }, timeoutMs)
    }

    private suspend fun finishOrStop(jobs: List<Job>, timeoutMs: Long) {
        if (jobs.isEmpty()) return
        if (withTimeoutOrNull(timeoutMs) { jobs.joinAll() } == null) {
            jobs.forEach { it.cancel() }
            jobs.joinAll()
        }
    }

    companion object {
        /** As long as the loading screen waits for setup. */
        const val WAIT_MS = 10_000L
    }
}
