package com.screenlake.recorder.services

import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.ParticipantDataGate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityRunAccountTest {

    private val gate = ParticipantDataGate()
    private var stored: UserEntity? = UserEntity(email = "participant@example.com")
    private var lookups = 0
    private var lookupFails = false
    private var inMemory: UserEntity? = null
    private val account = AccessibilityRunAccount(gate, current = { inMemory }) {
        lookups++
        if (lookupFails) throw IllegalStateException("disk")
        stored
    }

    @Test
    fun `passes write while the account is unchanged`() = runTest {
        account.start(gate.generation())

        assertTrue(account.readyForPass())
        assertTrue(account.readyForPass())
        assertEquals(1, lookups)
    }

    @Test
    fun `after a sign-out the run idles, then picks up the next account without a screen change`() = runTest {
        account.start(gate.generation())

        // Sign-out: the change moves the generation on, and the user row is gone.
        gate.beginChange()
        stored = null
        gate.endChange()
        assertFalse(account.readyForPass())
        assertNull(account.user)

        // No participant: every pass is skipped and looks again, without failing.
        assertFalse(account.readyForPass())
        assertFalse(account.readyForPass())

        // A login: the next pass reads the new participant, the one after writes under them.
        gate.beginChange()
        stored = UserEntity(email = "next@example.com")
        gate.endChange()
        assertFalse(account.readyForPass())
        assertEquals("next@example.com", account.user?.email)
        assertEquals(gate.generation(), account.generation)
        assertTrue(account.readyForPass())
    }

    @Test
    fun `a run queued before an account change writes nothing until it has read the account again`() = runTest {
        val queued = gate.generation()
        gate.beginChange()
        gate.endChange()
        account.start(queued)

        assertFalse(account.readyForPass())
        assertTrue(account.readyForPass())
    }

    @Test
    fun `a failed participant read idles the run, which reads again on the next pass`() = runTest {
        lookupFails = true
        account.start(gate.generation())
        assertNull(account.user)
        assertFalse(account.readyForPass())

        lookupFails = false
        assertFalse(account.readyForPass())
        assertTrue(account.readyForPass())
    }

    @Test
    fun `an invite code entered mid-run is on the next pass's participant`() = runTest {
        account.start(gate.generation())
        assertNull(account.user?.emailHash)

        // Entering an invite code updates the same account's row and the in-memory user, and
        // does not move the generation.
        inMemory = UserEntity(email = "participant@example.com", emailHash = "INVITE1")

        assertTrue(account.readyForPass())
        assertEquals("INVITE1", account.user?.emailHash)
        assertEquals(1, lookups)
    }

    @Test
    fun `another account's in-memory user is never taken without an account change`() = runTest {
        account.start(gate.generation())
        inMemory = UserEntity(email = "someone-else@example.com", emailHash = "OTHER")

        assertTrue(account.readyForPass())
        assertEquals("participant@example.com", account.user?.email)
    }
}
