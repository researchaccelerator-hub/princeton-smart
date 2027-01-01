package com.screenlake.ui.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.screenlake.R
import com.screenlake.databinding.FragmentParticipantInfoBinding
import com.screenlake.recorder.constants.ResearchConfig
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class ParticipantInfoFragment : Fragment() {

    private var _binding: FragmentParticipantInfoBinding? = null
    private val binding get() = checkNotNull(_binding) { "View binding used outside onCreateView..onDestroyView" }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentParticipantInfoBinding.inflate(inflater, container, false)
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

        if (!ResearchConfig.SCREENSHOTS_ENABLED) {
            binding.participantInfoCollectsBody.setText(R.string.participant_info_collects_body_accessibility_only)
            binding.participantInfoStopBody.setText(R.string.participant_info_stop_body_accessibility_only)
        }

        binding.participantInfoCloseButton.setOnClickListener {
            findNavController().popBackStack()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
