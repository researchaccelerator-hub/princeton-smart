package com.screenlake.di

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatchersModuleTest {

    @Test
    fun `qualified dispatchers map to the matching Dispatchers`() {
        assertSame(Dispatchers.IO, DispatchersModule.provideIoDispatcher())
        assertSame(Dispatchers.Default, DispatchersModule.provideDefaultDispatcher())
        assertSame(Dispatchers.Main, DispatchersModule.provideMainDispatcher())
    }

    @Test
    fun `application scope runs on the given dispatcher`() {
        val dispatcher = StandardTestDispatcher()
        val scope = DispatchersModule.provideApplicationScope(dispatcher)
        try {
            assertSame(dispatcher, scope.coroutineContext[CoroutineDispatcher])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a failed child does not cancel the application scope or its siblings`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = DispatchersModule.provideApplicationScope(dispatcher)
        val errors = mutableListOf<Throwable>()
        val handler = CoroutineExceptionHandler { _, e -> errors += e }
        var siblingFinished = false
        try {
            scope.launch(handler) { error("boom") }
            scope.launch { siblingFinished = true }
            advanceUntilIdle()

            assertEquals(1, errors.size)
            assertTrue(siblingFinished)
            assertTrue(scope.coroutineContext[Job]!!.isActive)
        } finally {
            scope.cancel()
        }
    }
}
