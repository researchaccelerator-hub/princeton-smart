package com.screenlake.ui.fragments

import android.content.Context
import android.os.Bundle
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
import androidx.navigation.navOptions
import com.screenlake.R
import com.screenlake.databinding.LoginOrRegisterBinding
import com.screenlake.ui.register.ChooserState
import com.screenlake.ui.register.RegisterOrLoginViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class RegisterOrLoginFragment : Fragment() {

    private var _binding: LoginOrRegisterBinding? = null
    private val binding get() = _binding!!

    private val chooserModel: RegisterOrLoginViewModel by viewModels()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.loginLayout.visibility = View.INVISIBLE
        chooserModel.onShown()

        // Rendered while started only: a decision made while the screen was stopped is acted on
        // when it starts again, never from a coroutine that could navigate while stopped.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                chooserModel.state.collect { state ->
                    binding.loginLayout.visibility =
                        if (state == ChooserState.SHOW_CHOICES) View.VISIBLE else View.INVISIBLE
                    when (state) {
                        ChooserState.TO_LOGIN -> {
                            chooserModel.onRouted()
                            findNavController().navigate(R.id.loginFragment)
                        }

                        ChooserState.TO_RECORDING -> {
                            chooserModel.onRouted()
                            // Home replaces the chooser: Back from Home leaves the app.
                            findNavController().navigate(
                                R.id.screenRecordFragment,
                                null,
                                navOptions { popUpTo(R.id.registerOrLoginFragment) { inclusive = true } }
                            )
                        }

                        else -> Unit
                    }
                }
            }
        }

        // A choice also routes away: coming back decides again (setup, recovery, participant).
        binding.sendToLoginButton.setOnClickListener {
            chooserModel.onRouted()
            findNavController().navigate(R.id.loginFragment)
        }

        binding.sendToRegisterButton.setOnClickListener {
            chooserModel.onRouted()
            findNavController().navigate(R.id.registerNameEmailFragment)
        }

        binding.aboutThisStudyLink.setOnClickListener {
            findNavController().navigate(R.id.action_registerOrLoginFragment_to_participantInfoFragment)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = LoginOrRegisterBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
