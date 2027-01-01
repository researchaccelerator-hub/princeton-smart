package com.screenlake.ui.fragments

import android.app.AlertDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.screenlake.R
import com.screenlake.data.model.AppStat
import com.screenlake.recorder.utilities.TimeUtility
import com.screenlake.recorder.viewmodels.WorkerProgressManager
import com.screenlake.ui.stats.StatsEffect
import com.screenlake.ui.stats.StatsUiState
import com.screenlake.ui.stats.StatsViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** Screenshot and upload stats. Renders [StatsViewModel]'s state. */
@AndroidEntryPoint
class ScreenshotStatsFragment : Fragment() {

    private val viewModel: StatsViewModel by viewModels()

    private lateinit var tvTotalCount: TextView
    private lateinit var tvRestrictedCount: TextView
    private lateinit var tvUnrestrictedCount: TextView
    private lateinit var tvFileCount: TextView
    private lateinit var tvOcrCompleteCount: TextView
    private lateinit var tvNullAppSegmentCount: TextView
    private lateinit var lastOcrTimeView: TextView
    private lateinit var lastUploadTime: TextView
    private lateinit var lastUploadSuccess: TextView
    private lateinit var uploadButton: Button
    private lateinit var viewUploadProgressTextView: TextView
    private lateinit var batteryOptimizationSwitch: SwitchCompat
    private val adapter = AppStatsAdapter()
    private var appStatsList: RecyclerView? = null
    private var shownByApp: List<AppStat>? = null

    private val batteryListener = CompoundButton.OnCheckedChangeListener { _, isChecked ->
        viewModel.onBatteryOptimizationChanged(isChecked)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? =
        inflater.inflate(R.layout.fragment_screenshot_stats, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        tvTotalCount = view.findViewById(R.id.tv_total_count)
        tvRestrictedCount = view.findViewById(R.id.tv_restricted_count)
        tvUnrestrictedCount = view.findViewById(R.id.tv_unrestricted_count)
        tvFileCount = view.findViewById(R.id.tv_file_count)
        tvOcrCompleteCount = view.findViewById(R.id.tv_ocr_complete_count)
        tvNullAppSegmentCount = view.findViewById(R.id.tv_null_app_segment_count)
        lastOcrTimeView = view.findViewById(R.id.last_ocr_time)
        uploadButton = view.findViewById(R.id.btn_upload_data)
        lastUploadTime = view.findViewById(R.id.last_upload_time)
        lastUploadSuccess = view.findViewById(R.id.last_upload_success)
        viewUploadProgressTextView = view.findViewById(R.id.tv_view_upload_progress)
        batteryOptimizationSwitch = view.findViewById(R.id.switch_battery_optimization)

        appStatsList = view.findViewById<RecyclerView>(R.id.rv_app_stats).apply {
            adapter = this@ScreenshotStatsFragment.adapter
            layoutManager = LinearLayoutManager(requireContext())
        }
        uploadButton.setOnClickListener { viewModel.onUploadClicked() }
        viewUploadProgressTextView.setOnClickListener {
            showUploadProgressDialog(WorkerProgressManager.progressUpdates.value.orEmpty())
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch {
                    viewModel.effects.collect {
                        when (it) {
                            StatsEffect.UploadQueuedWhileStopped ->
                                Toast.makeText(requireContext(), R.string.upload_stopped_queued, Toast.LENGTH_SHORT)
                                    .show()

                            StatsEffect.UploadQueueFailed ->
                                Toast.makeText(requireContext(), R.string.upload_queue_failed, Toast.LENGTH_SHORT)
                                    .show()
                        }
                    }
                }
            }
        }
    }

    private fun render(state: StatsUiState) {
        val counts = state.counts
        val status = state.status
        tvTotalCount.text = getString(R.string.stats_total_screenshots, counts.total)
        tvRestrictedCount.text = getString(R.string.stats_app_restricted, counts.restricted)
        tvUnrestrictedCount.text = getString(R.string.stats_not_restricted, counts.unrestricted)
        tvOcrCompleteCount.text = getString(R.string.stats_ocr_completed, counts.ocrComplete)
        tvNullAppSegmentCount.text = getString(R.string.stats_no_app_segment, counts.noAppSegment)
        val lastOcrTime =
            if (status.lastOcrTime == 0L) "0" else TimeUtility.getFormattedHhMmSsForDisplay(status.lastOcrTime)
        lastOcrTimeView.text = getString(R.string.stats_last_ocr, lastOcrTime, state.ocrRequested.toString())
        lastUploadTime.text = getString(
            R.string.stats_last_upload_time,
            TimeUtility.getFormattedHhMmSsForDisplay(status.lastUploadTime ?: 0)
        )
        lastUploadSuccess.text = getString(R.string.stats_last_upload_success, status.lastUploadSuccessful.toString())
        state.fileCounts?.let {
            tvFileCount.text = getString(
                R.string.stats_files_internal,
                getString(R.string.stats_file_counts, it.images, it.zips)
            )
        }
        // The list is redrawn only when it changes, not on every counter or file count update.
        if (state.byApp != shownByApp) {
            shownByApp = state.byApp
            adapter.submitList(state.byApp)
        }

        uploadButton.isEnabled = !state.uploadBusy
        uploadButton.setText(if (state.uploadBusy) R.string.record_uploading else R.string.stats_upload_button)
        viewUploadProgressTextView.visibility = if (state.uploadLogLinkShown) View.VISIBLE else View.INVISIBLE

        // Shown without the listener, so showing the stored value is not a change.
        batteryOptimizationSwitch.setOnCheckedChangeListener(null)
        state.batteryOptimizationDisabled?.let { batteryOptimizationSwitch.isChecked = it }
        batteryOptimizationSwitch.isEnabled = state.batteryOptimizationDisabled != null
        batteryOptimizationSwitch.setOnCheckedChangeListener(batteryListener)
    }

    private fun showUploadProgressDialog(logs: String) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_upload_progress, null)
        val logsTextView = dialogView.findViewById<TextView>(R.id.tv_upload_logs)
        logsTextView.isVerticalScrollBarEnabled = true
        logsTextView.text = logs
        WorkerProgressManager.progressUpdates.observe(viewLifecycleOwner) { logString ->
            updateLogDisplay(logsTextView, logString)
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.upload_progress_title)
            .setView(dialogView)
            .setPositiveButton(R.string.common_ok_uppercase, null)
            .show()
    }

    private fun updateLogDisplay(logTextView: TextView, logString: String) {
        // Each message already carries the time it was logged.
        logTextView.text = logString
        val scrollView = logTextView.parent as? ScrollView
        scrollView?.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onDestroyView() {
        // The adapter outlives the view: detach it, so it does not keep the old list alive.
        appStatsList?.adapter = null
        appStatsList = null
        super.onDestroyView()
    }
}
