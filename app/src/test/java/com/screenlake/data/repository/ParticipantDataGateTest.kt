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

    @Test
    fun `a cancelled caller keeps the change until its block has finished`() = runTest {
        val gate = ParticipantDataGate()
        val answer = CompletableDeferred<Unit>()
        var finished = false
        val caller = launch {
            gate.exclusive(ParticipantDataGate.WRITER_WAIT_MS) {
                answer.await() // the SDK's sign-out callback
                finished = true
            }
        }
        runCurrent()

        caller.cancel()
        runCurrent()
        assertTrue("still changing after the cancel", gate.changing.value)
        assertFalse(gate.beginChange())

        answer.complete(Unit)
        runCurrent()
        assertTrue(finished)
        assertFalse("the change ends once the block has finished", gate.changing.value)
    }

    @Test
    fun `a block that never finishes ends the change after the wait`() = runTest {
        val gate = ParticipantDataGate()
        val outcome = async { gate.exclusive(1_000L) { CompletableDeferred<Unit>().await() } }
        runCurrent()
        assertTrue(gate.changing.value)

        advanceTimeBy(1_001L)
        runCurrent()
        assertEquals(ParticipantDataGate.ChangeOutcome.TimedOut, outcome.await())
        assertFalse(gate.changing.value)
    }

    @Test
    fun `writers are refused while a sign-out's cleanup is pending, and admitted once it is done`() = runTest {
        var pending = true
        val gate = ParticipantDataGate { pending }

        assertFalse(gate.tryEnter())
        assertNull(gate.shared { "written" })
        assertEquals(0, gate.writerCount.value)

        pending = false
        assertEquals("written", gate.shared { "written" })
    }

    @Test
    fun `work queued before an account change is refused later, even after the change has ended`() = runTest {
        val gate = ParticipantDataGate()
        val queued = gate.generation()

        assertTrue(gate.beginChange())
        gate.endChange()

        assertNull(gate.shared(expectedGeneration = queued) { "written" })
        assertFalse(gate.tryEnter(queued))
        // Work queued now, under the current generation, is admitted.
        assertEquals("written", gate.shared(expectedGeneration = gate.generation()) { "written" })
        // And work that captured nothing is unaffected.
        assertEquals("written", gate.shared { "written" })
    }

    @Test
    fun `work queued during an account change is refused once the change has ended`() = runTest {
        val gate = ParticipantDataGate()
        assertTrue(gate.beginChange())
        val queued = gate.generation()
        gate.endChange()

        assertNull(gate.shared(expectedGeneration = queued) { "written" })
    }

    @Test
    fun `an account change decided under an old generation is not run`() = runTest {
        val gate = ParticipantDataGate()
        val decidedUnder = gate.generation()
        gate.beginChange()
        gate.endChange()
        var ran = false

        val outcome = gate.exclusive(1_000, expectedGeneration = decidedUnder) { ran = true }

        assertEquals(ParticipantDataGate.ChangeOutcome.Stale, outcome)
        assertFalse(ran)
        assertFalse(gate.changing.value)
        assertEquals(
            ParticipantDataGate.ChangeOutcome.Done(Unit),
            gate.exclusive(1_000, expectedGeneration = gate.generation()) { ran = true }
        )
        assertTrue(ran)
    }
}
