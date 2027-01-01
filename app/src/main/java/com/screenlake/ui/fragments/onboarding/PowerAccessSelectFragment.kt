package com.screenlake.ui.fragments.onboarding

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.screenlake.R
import com.screenlake.databinding.FragmentPowerAccessSelectBinding
import com.screenlake.ui.permissions.PermissionStepEffect
import com.screenlake.ui.permissions.PermissionStepUiState
import com.screenlake.ui.permissions.PowerAccessViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** Onboarding: the battery optimization exemption. Renders [PowerAccessViewModel]'s state. */
@AndroidEntryPoint
class PowerAccessSelectFragment : Fragment() {

    private val viewModel: PowerAccessViewModel by viewModels()
    private var _binding: FragmentPowerAccessSelectBinding? = null
    private val binding get() = checkNotNull(_binding) { "View binding used outside onCreateView..onDestroyView" }

    private val batteryOptimizationLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { viewModel.refresh() }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentPowerAccessSelectBinding.inflate(inflater, container, false)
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

        binding.powerAccessSelectFragmentError.visibility = View.INVISIBLE
        binding.powerAccessSelectFragmentNext.setOnClickListener { viewModel.onNextClicked() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.effects.collect(::handle) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
    }

    private fun render(state: PermissionStepUiState) {
        binding.powerAccessSelectFragmentNext.text = getString(state.buttonLabel)
    }

    private fun handle(effect: PermissionStepEffect) {
        when (effect) {
            PermissionStepEffect.Continue -> findNavController().navigate(R.id.accessibilityAccessSelectFragment)
            PermissionStepEffect.RequestAccess -> requestDisableBatteryOptimization()
        }
    }

    private fun requestDisableBatteryOptimization() {
        try {
            batteryOptimizationLauncher.launch(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${requireContext().packageName}")
                }
            )
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
            } catch (e: Exception) {
                // Settings not available on this device; the button stays as it is.
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
