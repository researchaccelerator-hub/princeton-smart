package com.screenlake.testutil

import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import androidx.lifecycle.LiveData

/**
 * Helpers for tests that read LiveData the app writes with postValue from companion objects.
 *
 * The real main-thread handler behind postValue is bound to the first test's Robolectric looper,
 * and a postValue that never ran in an earlier test leaves the LiveData holding a pending value,
 * so every later postValue on it is dropped. These make postValue synchronous and clear that
 * leftover state.
 */
object LiveDataTestSupport {

    /** Runs LiveData tasks immediately, as InstantTaskExecutorRule does. */
    fun runTasksImmediately() {
        ArchTaskExecutor.getInstance().setDelegate(
            object : TaskExecutor() {
                override fun executeOnDiskIO(runnable: Runnable) = runnable.run()

                override fun postToMainThread(runnable: Runnable) = runnable.run()

                override fun isMainThread() = true
            }
        )
    }

    fun restoreExecutor() {
        ArchTaskExecutor.getInstance().setDelegate(null)
    }

    /** Drops a postValue left pending by an earlier test so the next postValue is delivered. */
    fun clearPendingPost(vararg liveData: LiveData<*>) {
        val pending = LiveData::class.java.getDeclaredField("mPendingData").apply { isAccessible = true }
        val notSet = LiveData::class.java.getDeclaredField("NOT_SET").apply { isAccessible = true }.get(null)
        liveData.forEach { pending.set(it, notSet) }
    }
}
