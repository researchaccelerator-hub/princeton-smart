package com.screenlake.ui.fragments.onboarding

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import com.screenlake.R
import com.screenlake.databinding.FragmentEnterEmailPasswordResetBinding
import com.screenlake.recorder.authentication.AuthRepository
import com.screenlake.recorder.authentication.AuthResult
import com.screenlake.recorder.services.util.CognitoErrorHelper
import com.screenlake.recorder.utilities.HardwareChecks
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch
import timber.log.Timber

@AndroidEntryPoint
class ResetPasswordForEmailFragment : Fragment() {

    @Inject
    lateinit var authRepository: AuthRepository

    private var _binding: FragmentEnterEmailPasswordResetBinding? = null
    private val binding get() = _binding!!

    /** The email whose reset code was sent: the one the request was made for, not the field's text now. */
    private var resetCodeSentTo = MutableLiveData<String>()
    private var resetErrorMsg = MutableLiveData<String>()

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

        val imm: InputMethodManager? =
            activity?.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager?

        imm?.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)

        binding.registerNameEmailFragmentEmailCancel.setOnClickListener {
            hideKeyboard()
            findNavController().navigate(R.id.closeRegisterWindow)
        }

        binding.resetPasswordNext.setOnClickListener {
            if (HardwareChecks.isConnected(requireContext())) {
                // One request at a time, so an earlier answer cannot be taken for a later email.
                binding.resetPasswordNext.isEnabled = false
                resetPasswordRequest(binding.resetPasswordEmailText.text.toString().trim())
                binding.resetPasswordNext.text = getString(R.string.sending)
            } else {
                binding.resetPasswordNext.text = getString(R.string.connect_to_wifi)
            }
        }

        resetCodeSentTo.observe(
            viewLifecycleOwner,
            Observer { sentTo ->
                hideKeyboard()
                findNavController().navigate(
                    R.id.registerConfirmPasswordResetFragment,
                    bundleOf(RegisterConfirmPasswordResetFragment.ARG_EMAIL to sentTo)
                )
            }
        )

        resetErrorMsg.observe(
            viewLifecycleOwner,
            Observer {
                binding.resetPasswordEmailText.error = it
            }
        )
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        _binding = FragmentEnterEmailPasswordResetBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun resetPasswordRequest(username: String) {
        val appContext = requireContext().applicationContext
        // Tied to the view, so a late answer is dropped once the participant has left this screen.
        viewLifecycleOwner.lifecycleScope.launch {
            when (val result = authRepository.resetPassword(username)) {
                AuthResult.Success -> resetCodeSentTo.postValue(username)

                is AuthResult.Failure -> {
                    _binding?.resetPasswordNext?.isEnabled = true
                    resetErrorMsg.postValue(CognitoErrorHelper.getReadableMessage(appContext, result.error))
                    Timber.tag("ResetPassword").d("Password reset failed ${result.error}")
                }
            }
        }
    }

    fun Fragment.hideKeyboard() {
        view?.let { activity?.hideKeyboard(it) }
    }

    fun Context.hideKeyboard(view: View) {
        val inputMethodManager = getSystemService(Activity.INPUT_METHOD_SERVICE) as InputMethodManager
        inputMethodManager.hideSoftInputFromWindow(view.windowToken, 0)
    }
}
