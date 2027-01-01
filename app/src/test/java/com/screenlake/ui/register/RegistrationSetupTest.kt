package com.screenlake.ui.register

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A registration's background setup never writes after a newer login or registration. */
@OptIn(ExperimentalCoroutinesApi::class)
class RegistrationSetupTest {

    private val setup = RegistrationSetup()

    @Test
    fun `a login waits for a setup that finishes in time`() = runTest {
        val insert = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        setup.launch(backgroundScope) {
            insert.await()
            writes += "setup"
        }

        val login = launch {
            setup.finishOrStop()
            writes += "login"
        }
        advanceTimeBy(5_000)
        assertFalse(login.isCompleted)
        insert.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("setup", "login"), writes)
    }

    @Test
    fun `a setup still stuck when the wait runs out is stopped and never writes`() = runTest {
        val writes = mutableListOf<String>()
        val stuck = CompletableDeferred<Unit>()
        val job = setup.launch(backgroundScope) {
            stuck.await()
            writes += "setup"
        }

        launch {
            setup.finishOrStop()
            writes += "login"
        }
        advanceTimeBy(RegistrationSetup.WAIT_MS + 1)
        stuck.complete(Unit)
        advanceUntilIdle()

        assertTrue(job.isCancelled)
        assertEquals(listOf("login"), writes)
    }

    @Test
    fun `a new registration's setup starts only after the earlier one`() = runTest {
        val writes = mutableListOf<String>()
        val first = CompletableDeferred<Unit>()
        setup.launch(backgroundScope) {
            first.await()
            writes += "first"
        }
        setup.launch(backgroundScope) { writes += "second" }
        advanceTimeBy(1_000)
        assertEquals(emptyList<String>(), writes)

        first.complete(Unit)
        // Only background work is left, which advanceUntilIdle does not wait for.
        runCurrent()

        assertEquals(listOf("first", "second"), writes)
    }

    @Test
    fun `cancelling a queued setup does not hide the earlier one still running`() = runTest {
        val firstDone = CompletableDeferred<Unit>()
        setup.launch(backgroundScope) { firstDone.await() }
        val second = setup.launch(backgroundScope) { }
        runCurrent()
        // The queued second setup is stopped while the first still runs.
        second.cancel()
        runCurrent()

        val login = launch { setup.finishOrStop() }
        advanceTimeBy(5_000)
        assertFalse("the login still waits for the first setup", login.isCompleted)

        firstDone.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertTrue(login.isCompleted)
    }

    @Test
    fun `with no setup running a login goes straight on`() = runTest {
        setup.finishOrStop()
        assertEquals(0L, testScheduler.currentTime)
    }
}
