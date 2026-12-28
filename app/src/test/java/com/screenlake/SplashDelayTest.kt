package com.screenlake

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** The pre-Android 12 splash must not open MainActivity while it is in the background (AC-1562). */
@OptIn(ExperimentalCoroutinesApi::class)
class SplashDelayTest {

    private val dispatcher = StandardTestDispatcher()

    private class TestOwner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `runs once after the delay while visible`() = runTest(dispatcher) {
        val owner = TestOwner().apply { registry.currentState = Lifecycle.State.RESUMED }
        var runs = 0
        owner.runAfterVisibleDelay(2_000) { runs++ }

        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(0, runs)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, runs)
    }

    @Test
    fun `does not run while stopped and restarts the wait when visible again`() = runTest(dispatcher) {
        val owner = TestOwner().apply { registry.currentState = Lifecycle.State.RESUMED }
        var runs = 0
        owner.runAfterVisibleDelay(2_000) { runs++ }

        advanceTimeBy(1_000)
        runCurrent()
        owner.registry.currentState = Lifecycle.State.CREATED // Home pressed: stopped, not destroyed
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(0, runs)

        owner.registry.currentState = Lifecycle.State.RESUMED
        runCurrent()
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(0, runs)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, runs)
    }

    @Test
    fun `does not run after the screen is destroyed`() = runTest(dispatcher) {
        val owner = TestOwner().apply { registry.currentState = Lifecycle.State.RESUMED }
        var runs = 0
        owner.runAfterVisibleDelay(2_000) { runs++ }

        owner.registry.currentState = Lifecycle.State.DESTROYED
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(0, runs)
    }
}
