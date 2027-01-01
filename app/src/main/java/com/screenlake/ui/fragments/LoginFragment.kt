package com.screenlake.ui.fragments

import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.navigation.navOptions
import com.screenlake.R
import com.screenlake.databinding.FragmentLoginBinding
import com.screenlake.recorder.services.util.CognitoErrorHelper
import com.screenlake.recorder.utilities.hideKeyboard
import com.screenlake.recorder.viewmodels.MainViewModel
import com.screenlake.ui.login.LoginEffect
import com.screenlake.ui.login.LoginUiState
import com.screenlake.ui.login.LoginViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** The login screen: renders [LoginViewModel]'s state and carries out its dialogs and navigation. */
@AndroidEntryPoint
class LoginFragment : Fragment() {

    private val mainViewModel: MainViewModel by activityViewModels()
    private val viewModel: LoginViewModel by viewModels()
    private lateinit var binding: FragmentLoginBinding

    /** Swallows the system back gesture while a login runs; enabled from the state. */
    private val blockBackWhileLoggingIn = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = Unit
    }

    /** The different-account question while it is on screen; recreated from the state. */
    private var differentAccountDialog: AlertDialog? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = FragmentLoginBinding.inflate(inflater, container, false)

        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        mainViewModel.isOnPastOnBoarding(false)

        // On edge-to-edge displays (mandatory from Android 15+), adjustResize no longer
        // moves the layout automatically. Apply the IME (keyboard) inset as bottom padding
        // on the ScrollView so the input fields stay visible while typing.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, imeBottom))
            insets
        }

        setupListeners()
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, blockBackWhileLoggingIn)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.effects.collect(::handle) }
            }
        }
    }

    private fun onBackClicked() {
        if (!viewModel.state.value.navigationEnabled) return
        findNavController().navigate(R.id.registerOrLoginFragment)
    }

    private fun onResetPasswordClicked() {
        if (!viewModel.state.value.navigationEnabled) return
        findNavController().navigate(R.id.resetPasswordForEmailFragment)
    }

    private fun setupListeners() {
        binding.loginResetPassword.setOnClickListener { onResetPasswordClicked() }
        binding.loginBack.setOnClickListener { onBackClicked() }

        binding.loginUser.setOnClickListener {
            hideKeyboard()
            viewModel.onLoginClicked(
                email = binding.loginEmail.editText?.text.toString(),
                password = binding.loginPassword.editText?.text.toString()
            )
        }

        binding.loginEmail.editText?.doOnTextChanged { _, _, _, _ -> viewModel.onInputChanged() }
        binding.loginPassword.editText?.doOnTextChanged { _, _, _, _ -> viewModel.onInputChanged() }
    }

    private fun render(state: LoginUiState) {
        binding.loginUser.text = getString(state.button.label)
        binding.loginBack.isEnabled = state.navigationEnabled
        binding.loginResetPassword.isEnabled = state.navigationEnabled
        blockBackWhileLoggingIn.isEnabled = !state.navigationEnabled
        binding.loginEmail.error = state.emailError?.let(::getString)
        binding.loginPassword.error = state.passwordError?.let(::getString)
        val email = state.confirmDifferentAccount
        if (email == null) {
            differentAccountDialog?.dismiss()
            differentAccountDialog = null
        } else if (differentAccountDialog?.isShowing != true) {
            differentAccountDialog = confirmDifferentAccount(email)
        }
    }

    override fun onDestroyView() {
        // The dialog belongs to this view; the state shows it again on the next one.
        differentAccountDialog?.dismiss()
        differentAccountDialog = null
        super.onDestroyView()
    }

    private fun handle(effect: LoginEffect) {
        when (effect) {
            LoginEffect.ShowRecoveryMessage -> alertView(getString(R.string.auth_recovery_message))

            LoginEffect.ShowLoginFailed -> {
                alertView(getString(R.string.your_login_was_incorrect))
                binding.loginPassword.editText?.text?.clear()
            }

            is LoginEffect.ShowMessage -> Toast.makeText(requireContext(), effect.message, Toast.LENGTH_LONG).show()

            is LoginEffect.ShowError -> Toast.makeText(
                requireContext(),
                CognitoErrorHelper.getReadableMessage(requireContext(), effect.error),
                Toast.LENGTH_LONG
            ).show()

            LoginEffect.MarkSignedIn -> markSignedIn()

            // Home becomes the only screen: Back from it must not return to a finished login or
            // to the register-or-login chooser behind it.
            LoginEffect.OpenHome -> findNavController().navigate(
                R.id.screenRecordFragment,
                null,
                navOptions { popUpTo(R.id.nav_graph) { inclusive = true } }
            )

            LoginEffect.OpenConfirmEmail -> findNavController().navigate(R.id.registerConfirmEmailFragment)
        }
    }

    /** Records in the activity's preferences that the participant is signed in. */
    private fun markSignedIn() {
        val sharedPref = activity?.getPreferences(Context.MODE_PRIVATE) ?: return
        with(sharedPref.edit()) {
            putBoolean(getString(R.string.is_signed_out), false)
            apply()
        }
    }

    private fun alertView(message: String) {
        AlertDialog.Builder(context)
            .setIcon(R.drawable.ic_baseline_error_outline_24)
            .setMessage(message)
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    /** Another participant's data is waiting to upload; signing in with this account deletes it. */
    private fun confirmDifferentAccount(email: String): AlertDialog = AlertDialog.Builder(context)
        .setIcon(R.drawable.ic_baseline_error_outline_24)
        .setTitle(R.string.different_account_title)
        .setMessage(getString(R.string.different_account_message, email))
        .setCancelable(false)
        .setPositiveButton(R.string.different_account_continue) { _, _ -> viewModel.onDifferentAccountConfirmed() }
        .setNegativeButton(R.string.cancel) { _, _ -> viewModel.onDifferentAccountCancelled() }
        .show()
}
