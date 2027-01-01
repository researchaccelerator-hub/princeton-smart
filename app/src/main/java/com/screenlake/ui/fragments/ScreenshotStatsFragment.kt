package com.screenlake.ui.fragments

import android.app.AlertDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.screenlake.R
import com.screenlake.data.model.AppStat
import com.screenlake.databinding.DialogUploadProgressBinding
import com.screenlake.databinding.FragmentScreenshotStatsBinding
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

    private var _binding: FragmentScreenshotStatsBinding? = null

    // Valid between onCreateView and onDestroyView.
    private val binding get() = checkNotNull(_binding) { "View binding used outside onCreateView..onDestroyView" }
    private val adapter = AppStatsAdapter()
    private var shownByApp: List<AppStat>? = null

    private val batteryListener = CompoundButton.OnCheckedChangeListener { _, isChecked ->
        viewModel.onBatteryOptimizationChanged(isChecked)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentScreenshotStatsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rvAppStats.apply {
            adapter = this@ScreenshotStatsFragment.adapter
            layoutManager = LinearLayoutManager(requireContext())
        }
        binding.btnUploadData.setOnClickListener { viewModel.onUploadClicked() }
        binding.tvViewUploadProgress.setOnClickListener {
            showUploadProgressDialog(WorkerProgressManager.progressUpdates.value)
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
        binding.tvTotalCount.text = getString(R.string.stats_total_screenshots, counts.total)
        binding.tvRestrictedCount.text = getString(R.string.stats_app_restricted, counts.restricted)
        binding.tvUnrestrictedCount.text = getString(R.string.stats_not_restricted, counts.unrestricted)
        binding.tvOcrCompleteCount.text = getString(R.string.stats_ocr_completed, counts.ocrComplete)
        binding.tvNullAppSegmentCount.text = getString(R.string.stats_no_app_segment, counts.noAppSegment)
        val lastOcrTime =
            if (status.lastOcrTime == 0L) "0" else TimeUtility.getFormattedHhMmSsForDisplay(status.lastOcrTime)
        binding.lastOcrTime.text = getString(R.string.stats_last_ocr, lastOcrTime, state.ocrRequested.toString())
        binding.lastUploadTime.text = getString(
            R.string.stats_last_upload_time,
            TimeUtility.getFormattedHhMmSsForDisplay(status.lastUploadTime ?: 0)
        )
        binding.lastUploadSuccess.text =
            getString(R.string.stats_last_upload_success, status.lastUploadSuccessful.toString())
        state.fileCounts?.let {
            binding.tvFileCount.text = getString(
                R.string.stats_files_internal,
                getString(R.string.stats_file_counts, it.images, it.zips)
            )
        }
        // The list is redrawn only when it changes, not on every counter or file count update.
        if (state.byApp != shownByApp) {
            shownByApp = state.byApp
            adapter.submitList(state.byApp)
        }

        binding.btnUploadData.isEnabled = !state.uploadBusy
        binding.btnUploadData.setText(if (state.uploadBusy) R.string.record_uploading else R.string.stats_upload_button)
        binding.tvViewUploadProgress.visibility = if (state.uploadLogLinkShown) View.VISIBLE else View.INVISIBLE

        // Shown without the listener, so showing the stored value is not a change.
        binding.switchBatteryOptimization.setOnCheckedChangeListener(null)
        state.batteryOptimizationDisabled?.let { binding.switchBatteryOptimization.isChecked = it }
        binding.switchBatteryOptimization.isEnabled = state.batteryOptimizationDisabled != null
        binding.switchBatteryOptimization.setOnCheckedChangeListener(batteryListener)
    }

    private fun showUploadProgressDialog(logs: String) {
        val dialogBinding = DialogUploadProgressBinding.inflate(layoutInflater)
        val logsTextView = dialogBinding.tvUploadLogs
        logsTextView.isVerticalScrollBarEnabled = true
        logsTextView.text = logs
        // Follows the log while the dialog is open and the screen started; each dialog's
        // collection ends with it (an observer used to stay for the view's whole life).
        val following = viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                WorkerProgressManager.progressUpdates.collect { updateLogDisplay(logsTextView, it) }
            }
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.upload_progress_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.common_ok_uppercase, null)
            .setOnDismissListener { following.cancel() }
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
        binding.rvAppStats.adapter = null
        _binding = null
        super.onDestroyView()
    }
}
