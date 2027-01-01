package com.screenlake.ui.stats

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.screenlake.data.model.AppStat
import com.screenlake.data.model.ScreenshotCounts
import com.screenlake.data.model.ScreenshotStats
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.ScreenshotRepository
import com.screenlake.data.repository.SettingsRepository
import com.screenlake.recorder.viewmodels.WorkerProgressManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class StatsViewModelTest {

    private val stats = MutableStateFlow(ScreenshotStats())
    private val screenshotRepository = mockk<ScreenshotRepository> {
        every { observeStats() } returns stats
    }
    private val batteryLoad = CompletableDeferred<Boolean>()
    private val settingsRepository = mockk<SettingsRepository>(relaxed = true) {
        coEvery { isBatteryOptimizationDisabled() } coAnswers { batteryLoad.await() }
    }
    private val captureState = CaptureStateRepository()

    private val sources = object : StatsSources {
        val busy = MutableStateFlow(false)
        var scans = 0
        var labelLookups = 0
        var uploadWorkBusyOverride: kotlinx.coroutines.flow.Flow<Boolean>? = null
        override val uploadWorkBusy: kotlinx.coroutines.flow.Flow<Boolean>
            get() = uploadWorkBusyOverride ?: busy
        override suspend fun countFiles(): FileCounts {
            scans++
            return FileCounts(images = scans, zips = 0)
        }
        override fun appLabel(packageName: String): String {
            labelLookups++
            return packageName.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }
    }
    private var zipsQueued = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.viewModel(): StatsViewModel {
        val vm = StatsViewModel(
            ApplicationProvider.getApplicationContext(),
            screenshotRepository,
            captureState,
            settingsRepository,
            sources,
            UnconfinedTestDispatcher(testScheduler)
        ).apply { enqueueZipThenUpload = { zipsQueued++ } }
        return vm
    }

    /** The screen showing the state, as the fragment does. */
    private fun TestScope.show(vm: StatsViewModel): Job =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

    @Test
    fun `counters and per-app counts show, with app labels looked up once`() = runTest {
        val vm = viewModel()
        show(vm)

        stats.value = ScreenshotStats(ScreenshotCounts(total = 3), listOf(AppStat("com.x.notes", 3)))
        stats.value = ScreenshotStats(ScreenshotCounts(total = 4), listOf(AppStat("com.x.notes", 4)))

        assertEquals(4, vm.state.value.counts.total)
        assertEquals(listOf(AppStat("Notes", 4)), vm.state.value.byApp)
        assertEquals(1, sources.labelLookups)
    }

    @Test
    fun `files are counted at once and again every five seconds while shown`() = runTest {
        val vm = viewModel()
        val shown = show(vm)
        runCurrent()
        assertEquals(1, vm.state.value.fileCounts?.images)

        advanceTimeBy(5_001)
        assertEquals(2, vm.state.value.fileCounts?.images)

        // Left: after the stop timeout, nothing more is scanned.
        shown.cancel()
        advanceTimeBy(60_000)
        assertEquals(2 + 1, sources.scans)
    }

    @Test
    fun `an upload finishing rescans the files at once`() = runTest {
        val vm = viewModel()
        show(vm)
        runCurrent()
        sources.busy.value = true
        assertTrue(vm.state.value.uploadBusy)

        sources.busy.value = false

        assertFalse(vm.state.value.uploadBusy)
        assertEquals(2, vm.state.value.fileCounts?.images)
    }

    @Test
    fun `the upload log link follows the log, with no main-thread post to wait for`() = runTest {
        WorkerProgressManager.clear()
        val vm = viewModel()
        show(vm)
        assertFalse(vm.state.value.uploadLogLinkShown)

        WorkerProgressManager.updateProgress("Uploading 1 of 2")
        assertTrue(vm.state.value.uploadLogLinkShown)

        WorkerProgressManager.clear()
        assertFalse(vm.state.value.uploadLogLinkShown)
    }

    @Test
    fun `upload while recording asks the service for OCR and then the upload`() = runTest {
        captureState.setRunning(true)
        val vm = viewModel()
        show(vm)

        vm.onUploadClicked()
        assertTrue("the button waits at once", vm.state.value.uploadBusy)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(true, vm.state.value.ocrRequested)
        assertTrue(vm.state.value.uploadLogLinkShown)
        assertEquals(0, zipsQueued)
    }

    @Test
    fun `upload while stopped queues the zip and says only ready screenshots go`() = runTest {
        captureState.setRunning(false)
        val vm = viewModel()
        show(vm)

        vm.effects.test {
            vm.onUploadClicked()
            assertEquals(StatsEffect.UploadQueuedWhileStopped, awaitItem())
        }
        assertEquals(1, zipsQueued)
        assertTrue(vm.state.value.uploadBusy)

        // A second tap while it waits does nothing.
        vm.onUploadClicked()
        assertEquals(1, zipsQueued)
    }

    @Test
    fun `two taps before the state has loaded ask for the upload once`() = runTest {
        captureState.setRunning(false)
        val vm = viewModel()
        // Not shown yet: the state has not loaded, so it cannot say busy.

        vm.onUploadClicked()
        vm.onUploadClicked()

        assertEquals(1, zipsQueued)
    }

    @Test
    fun `the flows' first idle reading, arriving after a tap, does not free the button`() = runTest {
        captureState.setRunning(false)
        val vm = viewModel()

        // Tapped before the screen's flows have read anything; their first reading is idle.
        vm.onUploadClicked()
        show(vm)

        vm.onUploadClicked()
        assertEquals(1, zipsQueued)
        assertTrue(vm.state.value.uploadBusy)
    }

    @Test
    fun `a tap before the first reading of the upload work is refused`() = runTest {
        captureState.setRunning(false)
        // WorkManager has not answered yet, so an upload already running is not known.
        sources.uploadWorkBusyOverride = kotlinx.coroutines.flow.flow { awaitCancellation() }
        val vm = viewModel()
        show(vm)

        vm.effects.test {
            vm.onUploadClicked()
            expectNoEvents()
        }
        assertEquals(0, zipsQueued)
    }

    @Test
    fun `a tap while upload work runs is refused even before the stats have loaded`() = runTest {
        captureState.setRunning(false)
        // The stats query has not answered yet, so the screen's state has not loaded.
        every { screenshotRepository.observeStats() } returns kotlinx.coroutines.flow.flow { awaitCancellation() }
        sources.busy.value = true
        val vm = viewModel()
        show(vm)

        vm.effects.test {
            vm.onUploadClicked()
            // Refused before anything runs: nothing queued, no message, and (from the same early
            // return) the running upload's log is not cleared.
            expectNoEvents()
        }
        assertEquals(0, zipsQueued)
    }

    @Test
    fun `an upload that fails to queue frees the button and says so`() = runTest {
        captureState.setRunning(false)
        val vm = viewModel().apply { enqueueZipThenUpload = { throw IllegalStateException("WorkManager") } }
        show(vm)

        vm.effects.test {
            vm.onUploadClicked()
            assertEquals(StatsEffect.UploadQueueFailed, awaitItem())
        }
        assertFalse(vm.state.value.uploadBusy)
    }

    @Test
    fun `work that never shows as busy frees the button after a while`() = runTest {
        captureState.setRunning(false)
        val vm = viewModel()
        show(vm)

        vm.onUploadClicked()
        advanceTimeBy(StatsViewModel.UPLOAD_TAP_TIMEOUT_MS - 1)
        assertTrue(vm.state.value.uploadBusy)
        advanceTimeBy(2)

        assertFalse(vm.state.value.uploadBusy)
        vm.onUploadClicked()
        assertEquals(2, zipsQueued)
    }

    @Test
    fun `the battery switch is usable only once the stored choice has loaded, and saves changes`() = runTest {
        val vm = viewModel()
        show(vm)
        assertNull(vm.state.value.batteryOptimizationDisabled)

        vm.onBatteryOptimizationChanged(true)
        verify(exactly = 0) { settingsRepository.setBatteryOptimizationDisabled(any()) }

        batteryLoad.complete(false)
        runCurrent()
        assertEquals(false, vm.state.value.batteryOptimizationDisabled)

        vm.onBatteryOptimizationChanged(true)
        assertEquals(true, vm.state.value.batteryOptimizationDisabled)
        assertEquals(true, captureState.settings.value.optimizeUploads)
        verify(exactly = 1) { settingsRepository.setBatteryOptimizationDisabled(true) }
    }
}
