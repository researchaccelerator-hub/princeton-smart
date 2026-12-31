package com.screenlake.ui.fragments

import android.app.AlertDialog
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Dao
import androidx.room.Query
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.screenlake.R
import com.screenlake.data.database.ScreenshotDatabase
import com.screenlake.data.model.AppStat
import com.screenlake.data.model.ScreenshotStats
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.ScreenshotRepository
import com.screenlake.data.repository.SettingsRepository
import com.screenlake.di.DatabaseModule
import com.screenlake.recorder.services.UploadWorker
import com.screenlake.recorder.services.ZipFileWorker
import com.screenlake.recorder.utilities.BaseUtility
import com.screenlake.recorder.utilities.TimeUtility
import com.screenlake.recorder.viewmodels.WorkerProgressManager
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@AndroidEntryPoint
class ScreenshotStatsFragment : Fragment() {

    private lateinit var tvTotalCount: TextView
    private lateinit var tvRestrictedCount: TextView
    private lateinit var tvUnrestrictedCount: TextView
    private lateinit var tvFileCount: TextView
    private lateinit var tvOcrCompleteCount: TextView
    private lateinit var tvNullAppSegmentCount: TextView
    private lateinit var lastOcrTimeView: TextView
    private lateinit var rvAppStats: RecyclerView
    private lateinit var adapter: AppStatsAdapter
    private lateinit var lastUploadTime: TextView
    private lateinit var lastUploadSuccess: TextView
    private lateinit var uploadButton: Button
    private lateinit var viewUploadProgressTextView: TextView
    private var zipQueued = false
    private var zipRunning = false
    private var uploadRunning = false
    private var uploadButtonBusy = false

    /** Bumped to redraw the stats when an upload finishes; see [observeScreenshotStats]. */
    private val statsRefresh = MutableStateFlow(0)

    @Inject
    lateinit var screenshotRepository: ScreenshotRepository

    @Inject
    lateinit var captureState: CaptureStateRepository

    @Inject
    lateinit var settingsRepository: SettingsRepository

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? =
        inflater.inflate(R.layout.fragment_screenshot_stats, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Initialize views
        tvTotalCount = view.findViewById(R.id.tv_total_count)
        tvRestrictedCount = view.findViewById(R.id.tv_restricted_count)
        tvUnrestrictedCount = view.findViewById(R.id.tv_unrestricted_count)
        tvFileCount = view.findViewById(R.id.tv_file_count)
        tvOcrCompleteCount = view.findViewById(R.id.tv_ocr_complete_count)
        tvNullAppSegmentCount = view.findViewById(R.id.tv_null_app_segment_count)
        rvAppStats = view.findViewById(R.id.rv_app_stats)
        lastOcrTimeView = view.findViewById(R.id.last_ocr_time)
        uploadButton = view.findViewById<Button>(R.id.btn_upload_data)

        lastUploadTime = view.findViewById(R.id.last_upload_time)
        lastUploadSuccess = view.findViewById(R.id.last_upload_success)
        viewUploadProgressTextView = view.findViewById(R.id.tv_view_upload_progress)

        uploadButton.setOnClickListener {
            WorkerProgressManager.clear()
            if (captureState.isRunning == true) {
                WorkerProgressManager.updateProgress("Manual OCR zip and upload requested.")
                captureState.postOcrRequested(true)
            } else {
                // OCR runs in the recording service, so with recording stopped only screenshots
                // that already have their text are zipped; the rest upload after recording restarts.
                WorkerProgressManager.updateProgress("Manual zip and upload requested while recording is stopped.")
                ZipFileWorker.enqueueThenUpload(requireContext().applicationContext)
                Toast.makeText(requireContext(), R.string.upload_stopped_queued, Toast.LENGTH_SHORT).show()
            }
            uploadButton.isEnabled = false
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                captureState.ocrRequested.collect {
                    updateUploadButton()
                    updateUploadProgressLinkVisibility()
                }
            }
        }

        // WorkManager tags every request with its worker class, so these cover the hourly jobs
        // as well as the on-demand ones.
        val workManager = WorkManager.getInstance(requireContext())
        workManager.getWorkInfosForUniqueWorkLiveData(ZipFileWorker.ZIP_ON_DEMAND_WORK)
            .observe(viewLifecycleOwner) { infos ->
                zipQueued = infos.any { !it.state.isFinished }
                updateUploadButton()
            }
        workManager.getWorkInfosByTagLiveData(ZipFileWorker::class.java.name)
            .observe(viewLifecycleOwner) { infos ->
                zipRunning = infos.any { it.state == WorkInfo.State.RUNNING }
                updateUploadButton()
            }
        workManager.getWorkInfosByTagLiveData(UploadWorker::class.java.name)
            .observe(viewLifecycleOwner) { infos ->
                // A run waiting for a network does not hold the button.
                uploadRunning = infos.any { it.state == WorkInfo.State.RUNNING }
                updateUploadButton()
            }

        // Background uploads add to the log too, so show the link as soon as it has entries.
        WorkerProgressManager.progressUpdates.observe(viewLifecycleOwner) {
            updateUploadProgressLinkVisibility()
        }

        // Setup RecyclerView
        adapter = AppStatsAdapter()
        rvAppStats.adapter = adapter
        rvAppStats.layoutManager = LinearLayoutManager(requireContext())

        viewUploadProgressTextView = view.findViewById<TextView>(R.id.tv_view_upload_progress)

        viewUploadProgressTextView.setOnClickListener {
            showUploadProgressDialog(WorkerProgressManager.progressUpdates.value.orEmpty())
        }

        val batteryOptimizationSwitch = view.findViewById<SwitchCompat>(R.id.switch_battery_optimization)
        // Not tappable until the stored value is shown and the listener is attached, so a tap
        // during a slow load is not overwritten by the loaded value.
        batteryOptimizationSwitch.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            // Show the stored value before listening, so loading it does not count as a change.
            batteryOptimizationSwitch.isChecked = settingsRepository.isBatteryOptimizationDisabled()
            batteryOptimizationSwitch.setOnCheckedChangeListener { _, isChecked ->
                captureState.setOptimizeUploads(isChecked)
                // App-scoped save: leaving this screen does not cancel it.
                settingsRepository.setBatteryOptimizationDisabled(isChecked)
            }
            batteryOptimizationSwitch.isEnabled = true
        }

        observeScreenshotStats()
    }

    private fun showUploadProgressDialog(logs: String) {
        // Inflate the custom layout
        val dialogView = layoutInflater.inflate(R.layout.dialog_upload_progress, null)

        // Reference to the TextView in the layout
        val logsTextView = dialogView.findViewById<TextView>(R.id.tv_upload_logs)

        logsTextView.isVerticalScrollBarEnabled = true

        // Set the text logs
        logsTextView.text = logs

        WorkerProgressManager.progressUpdates.observe(viewLifecycleOwner) { logString ->
            updateLogDisplay(logsTextView, logString)
        }

        // Build the AlertDialog
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.upload_progress_title)
            .setView(dialogView)
            .setPositiveButton(R.string.common_ok_uppercase, null)
            .show()
    }

    /**
     * Shows the screenshot counters while the view is started. Room emits again whenever
     * `screenshot_table` changes; [statsRefresh] also redraws the values read outside it (file
     * counts, last OCR and upload) when an upload finishes. A newer emission cancels a redraw still
     * counting files.
     */
    private fun observeScreenshotStats() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(screenshotRepository.observeStats(), statsRefresh) { stats, _ -> stats }
                    .collectLatest { showScreenshotStats(it) }
            }
        }
    }

    private suspend fun showScreenshotStats(stats: ScreenshotStats) {
        val counts = stats.counts
        val status = captureState.status.value
        val lastOcrTime = if (status.lastOcrTime == 0L) {
            "0"
        } else {
            TimeUtility.getFormattedHhMmSsForDisplay(status.lastOcrTime)
        }

        val appStats = stats.byApp.map {
            AppStat(BaseUtility.getAppNameFromPackage(requireContext(), it.appPackage), it.count)
        }

        // Count files in internal storage
        val fileCount = withContext(Dispatchers.IO) {
            countFilesInDirectory(requireContext().applicationContext.filesDir)
        }

        // Update UI
        tvTotalCount.text = getString(R.string.stats_total_screenshots, counts.total)
        tvRestrictedCount.text = getString(R.string.stats_app_restricted, counts.restricted)
        tvUnrestrictedCount.text = getString(R.string.stats_not_restricted, counts.unrestricted)
        tvFileCount.text = getString(R.string.stats_files_internal, fileCount)
        tvOcrCompleteCount.text = getString(R.string.stats_ocr_completed, counts.ocrComplete)
        tvNullAppSegmentCount.text = getString(R.string.stats_no_app_segment, counts.noAppSegment)
        lastOcrTimeView.text =
            getString(R.string.stats_last_ocr, lastOcrTime, captureState.isOcrRequested.toString())
        lastUploadTime.text =
            getString(
                R.string.stats_last_upload_time,
                TimeUtility.getFormattedHhMmSsForDisplay(status.lastUploadTime ?: 0)
            )
        lastUploadSuccess.text =
            getString(R.string.stats_last_upload_success, status.lastUploadSuccessful.toString())
        adapter.submitList(appStats)
    }

    /**
     * Recursively counts all files in a directory and its subdirectories
     */
    private fun countFilesInDirectory(directory: File): String {
        // We'll keep counters as top-level vars so they can be updated in recursion
        var imageCount = 0
        var zipCount = 0

        // A helper (recursive) function that increments counts
        fun recurseFiles(dir: File) {
            // Safety check
            if (!dir.exists() || !dir.isDirectory) return

            dir.listFiles()?.forEach { file ->
                if (file.isDirectory) {
                    // Recurse into subdirectories
                    recurseFiles(file)
                } else if (file.isFile) {
                    // Check file extension in lowercase
                    val lowerName = file.name.lowercase()
                    when {
                        // You can add more image extensions as needed
                        lowerName.endsWith(".jpg") ||
                            lowerName.endsWith(".jpeg") ||
                            lowerName.endsWith(".png") ||
                            lowerName.endsWith(".gif") -> {
                            imageCount++
                        }

                        lowerName.endsWith(".zip") -> {
                            zipCount++
                        }
                    }
                }
            }
        }

        // Start recursion from the top-level directory
        recurseFiles(directory)

        // Return the desired string format
        return getString(R.string.stats_file_counts, imageCount, zipCount)
    }

    private fun updateUploadButton() {
        val busy = captureState.isOcrRequested == true || zipQueued || zipRunning || uploadRunning
        if (uploadButtonBusy && !busy) statsRefresh.value++
        uploadButtonBusy = busy
        uploadButton.isEnabled = !busy
        uploadButton.setText(if (busy) R.string.record_uploading else R.string.stats_upload_button)
    }

    private fun updateUploadProgressLinkVisibility() {
        val hasLog = !WorkerProgressManager.progressUpdates.value.isNullOrBlank()
        viewUploadProgressTextView.visibility =
            if (captureState.isOcrRequested == true || hasLog) View.VISIBLE else View.INVISIBLE
    }

    private fun updateLogDisplay(logTextView: TextView, logString: String) {
        // Each message already carries the time it was logged.
        logTextView.text = logString

        // Auto-scroll to the bottom
        val scrollView = logTextView.parent as? ScrollView
        scrollView?.post {
            scrollView.fullScroll(ScrollView.FOCUS_DOWN)
        }
    }
}

// The rest of the code remains the same...
