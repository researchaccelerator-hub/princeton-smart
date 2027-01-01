package com.screenlake.ui.fragments.onboarding

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.navigation.navOptions
import com.screenlake.R
import com.screenlake.databinding.FragmentRegisterConfirmPasswordBinding
import com.screenlake.ui.register.RegisterPasswordEffect
import com.screenlake.ui.register.RegisterPasswordUiState
import com.screenlake.ui.register.RegisterPasswordViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** Registration: choose a password. Renders [RegisterPasswordViewModel]'s state. */
@AndroidEntryPoint
class RegisterConfirmPassword : Fragment() {

    private val viewModel: RegisterPasswordViewModel by viewModels()
    private lateinit var binding: FragmentRegisterConfirmPasswordBinding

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

        binding.registerConfirmEmailCancel.setOnClickListener {
            hideKeyboard()
            findNavController().navigate(R.id.closeRegisterWindow)
        }

        binding.registerConfirmPasswordFirst.doOnTextChanged { text, _, _, _ ->
            viewModel.onPasswordChanged(text.toString())
            // Typing clears the field's error, and an equal state is not emitted again: re-render.
            render(viewModel.state.value)
        }

        binding.registerConfirmPasswordSecond.doOnTextChanged { _, _, _, _ -> viewModel.onConfirmationChanged() }

        binding.registerConfirmPasswordNext.setOnClickListener {
            viewModel.onNextClicked(
                password = binding.registerConfirmPasswordFirst.text.toString(),
                confirmation = binding.registerConfirmPasswordSecond.text.toString()
            )
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.effects.collect(::handle) }
            }
        }
    }

    private fun render(state: RegisterPasswordUiState) {
        binding.registerConfirmPasswordNext.text = getString(state.nextLabel)
        binding.registerConfirmPasswordFirst.setError(state.passwordError?.let(::getString), null)
        binding.registerConfirmPasswordSecond.setError(state.confirmationError?.let(::getString), null)
    }

    private fun handle(effect: RegisterPasswordEffect) {
        when (effect) {
            // Each registration step leaves the back stack as it moves on.
            RegisterPasswordEffect.OpenConfirmEmail -> findNavController().navigate(
                R.id.registerConfirmEmailFragment,
                null,
                navOptions { popUpTo(R.id.registerConfirmPassword) { inclusive = true } }
            )

            is RegisterPasswordEffect.ShowSignUpError -> {
                Toast.makeText(requireContext(), effect.message, Toast.LENGTH_LONG).show()
                AlertDialog.Builder(context)
                    .setIcon(R.drawable.ic_baseline_error_outline_24)
                    .setMessage(effect.message)
                    .setPositiveButton(R.string.ok) { _, _ -> viewModel.onErrorDismissed() }
                    .show()
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = FragmentRegisterConfirmPasswordBinding.inflate(inflater, container, false)
        return binding.root
    }

    private fun Fragment.hideKeyboard() {
        view?.let { activity?.hideKeyboard(it) }
    }

    private fun Context.hideKeyboard(view: View) {
        val inputMethodManager = getSystemService(Activity.INPUT_METHOD_SERVICE) as InputMethodManager
        inputMethodManager.hideSoftInputFromWindow(view.windowToken, 0)
    }

    companion object {
        // Still set by CloudAuthentication.signUp, which no screen calls any more; both go once
        // the Amplify 2.x change (which edits signUp) has merged, to avoid a conflict with it.
        var isRegisteredIn = MutableLiveData<Boolean>()
        var loginErrorMsg = MutableLiveData<String>()
    }
}
