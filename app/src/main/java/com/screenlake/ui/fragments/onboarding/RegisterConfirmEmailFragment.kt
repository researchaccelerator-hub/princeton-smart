package com.screenlake.ui.fragments.onboarding

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.navigation.navOptions
import com.screenlake.R
import com.screenlake.databinding.FragmentRegisterConfirmEmailBinding
import com.screenlake.recorder.utilities.hideKeyboard
import com.screenlake.ui.register.RegisterConfirmEmailEffect
import com.screenlake.ui.register.RegisterConfirmEmailUiState
import com.screenlake.ui.register.RegisterConfirmEmailViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** Registration: the emailed confirmation code. Renders [RegisterConfirmEmailViewModel]'s state. */
@AndroidEntryPoint
class RegisterConfirmEmailFragment : Fragment() {

    private val viewModel: RegisterConfirmEmailViewModel by viewModels()
    private lateinit var binding: FragmentRegisterConfirmEmailBinding

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, imeBottom))
            insets
        }

        binding.registerNameEmailFragmentCode.doOnTextChanged { _, _, _, _ -> viewModel.onCodeChanged() }

        binding.registerConfirmCodeNext.setOnClickListener {
            hideKeyboard()
            viewModel.onConfirmClicked(binding.registerNameEmailFragmentCode.text?.toString().orEmpty())
        }

        binding.resendConfirmation.setOnClickListener { viewModel.onResendClicked() }

        binding.registerConfirmEmailCodeCancel.setOnClickListener {
            hideKeyboard()
            findNavController().navigate(R.id.closeRegisterWindow)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch {
                    viewModel.effects.collect { effect ->
                        when (effect) {
                            // Each registration step leaves the back stack as it moves on.
                            RegisterConfirmEmailEffect.OpenLoading -> findNavController().navigate(
                                R.id.registerLoadingFragment,
                                null,
                                navOptions { popUpTo(R.id.registerConfirmEmailFragment) { inclusive = true } }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun render(state: RegisterConfirmEmailUiState) {
        binding.registerConfirmCodeNext.text = getString(state.confirmLabel)
        binding.registerNameEmailFragmentCode.error = state.codeError
        binding.resendConfirmation.text = getString(state.resendLabel)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = FragmentRegisterConfirmEmailBinding.inflate(inflater, container, false)
        return binding.root
    }
}
