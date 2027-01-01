package com.screenlake.data.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Writers of participant data and account changes (sign-outs) never overlap. */
@OptIn(ExperimentalCoroutinesApi::class)
class ParticipantDataGateTest {

    private val gate = ParticipantDataGate()

    @Test
    fun `writers run together, and none starts during an account change`() = runTest {
        assertEquals(1, gate.shared { gate.shared { 1 } })

        assertTrue(gate.beginChange())

        assertNull(gate.shared { error("must not run") })
        assertFalse(gate.tryEnter())
        gate.endChange()
        assertEquals(2, gate.shared { 2 })
    }

    @Test
    fun `an account change waits for a writer already running`() = runTest {
        val writing = CompletableDeferred<Unit>()
        launch { gate.shared { writing.await() } }
        runCurrent()

        val change = async { gate.exclusive(timeoutMs = 60_000) { "data step" } }
        advanceTimeBy(10_000)
        assertFalse("the data step waits for the writer", change.isCompleted)
        assertTrue(gate.changing.value)

        writing.complete(Unit)
        assertEquals(ParticipantDataGate.ChangeOutcome.Done("data step"), change.await())
        assertFalse(gate.changing.value)
    }

    @Test
    fun `a writer that does not finish in time fails the change, which then ends`() = runTest {
        gate.tryEnter()
        var ran = false

        val outcome = gate.exclusive(timeoutMs = 1_000) { ran = true }

        assertEquals(ParticipantDataGate.ChangeOutcome.TimedOut, outcome)
        assertFalse(ran)
        assertFalse(gate.changing.value)
    }

    @Test
    fun `two account changes never overlap`() = runTest {
        assertTrue(gate.beginChange()) // the manual sign-out
        var ran = false

        val forced = gate.exclusive(timeoutMs = 1_000) { ran = true }

        assertEquals(ParticipantDataGate.ChangeOutcome.Busy, forced)
        assertFalse(ran)
        // The first change still holds the gate: the refused one did not end it.
        assertTrue(gate.changing.value)
        assertFalse(gate.beginChange())
    }

    @Test
    fun `a writer that fails still leaves`() = runTest {
        runCatching { gate.shared { error("write failed") } }

        assertEquals(0, gate.writerCount.value)
    }
}
