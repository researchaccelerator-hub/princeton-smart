package com.screenlake.ui.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.screenlake.R
import com.screenlake.databinding.FragmentRestrictedAppsBinding
import com.screenlake.recorder.adapters.RestrictedAppAdapter
import com.screenlake.ui.restricted.RestrictedAppsEffect
import com.screenlake.ui.restricted.RestrictedAppsUiState
import com.screenlake.ui.restricted.RestrictedAppsViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** The apps the participant chooses not to record. Renders [RestrictedAppsViewModel]'s state. */
@AndroidEntryPoint
class RestrictedAppFragment : Fragment() {

    private val viewModel: RestrictedAppsViewModel by viewModels()
    private var _binding: FragmentRestrictedAppsBinding? = null
    private val binding get() = checkNotNull(_binding) { "View binding used outside onCreateView..onDestroyView" }
    private val adapter = RestrictedAppAdapter { app -> viewModel.onAppToggled(app) }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentRestrictedAppsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.listViewRestricted.adapter = adapter
        binding.listViewRestricted.layoutManager = LinearLayoutManager(requireContext())

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch {
                    viewModel.effects.collect {
                        when (it) {
                            RestrictedAppsEffect.SaveFailed -> Toast.makeText(
                                requireContext(),
                                R.string.restricted_app_save_failed,
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        }
    }

    private fun render(state: RestrictedAppsUiState) {
        binding.loadingBar.visibility = if (state.loading) View.VISIBLE else View.GONE
        adapter.submitList(state.apps)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        binding.listViewRestricted.adapter = null
        _binding = null
    }
}
