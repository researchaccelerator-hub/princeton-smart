package com.screenlake.ui.fragments.onboarding

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.screenlake.R
import com.screenlake.databinding.FragmentUsuageAccessSelectBinding
import com.screenlake.ui.permissions.PermissionStepEffect
import com.screenlake.ui.permissions.PermissionStepUiState
import com.screenlake.ui.permissions.UsageAccessViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** Onboarding: usage access. Renders [UsageAccessViewModel]'s state. */
@AndroidEntryPoint
class UsageAccessSelectFragment : Fragment() {

    private val viewModel: UsageAccessViewModel by viewModels()
    private var _binding: FragmentUsuageAccessSelectBinding? = null
    private val binding get() = checkNotNull(_binding) { "View binding used outside onCreateView..onDestroyView" }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentUsuageAccessSelectBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.usuageAccessSelectFragmentError.visibility = View.INVISIBLE
        binding.usuageAccessSelectFragmentNext.setOnClickListener { viewModel.onNextClicked() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.effects.collect(::handle) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Access is granted in system settings, outside the app.
        viewModel.refresh()
    }

    private fun render(state: PermissionStepUiState) {
        binding.usuageAccessSelectFragmentNext.text = getString(state.buttonLabel)
    }

    private fun handle(effect: PermissionStepEffect) {
        when (effect) {
            PermissionStepEffect.Continue -> findNavController().navigate(R.id.powerAccessFragment)
            PermissionStepEffect.RequestAccess -> showUsageAccessDialog()
        }
    }

    private fun showUsageAccessDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.screenlake))
            .setMessage(
                getString(
                    R.string.for_screenlake_to_work_properly_you_must_manually_permit_usage_access_this_is_so_we_can_stop_recording_data_sensitive_apps_for_privacy_reasons
                )
            )
            .setIcon(R.drawable.logo_just_square_small)
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                        data = Uri.parse("package:${requireContext().packageName}")
                    }
                )
            }
            .setNegativeButton(getString(R.string.cancel)) { dialog, _ -> dialog.cancel() }
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
