package com.screenlake.ui.fragments.onboarding

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import com.amplifyframework.auth.AuthException
import com.amplifyframework.core.Amplify
import com.screenlake.MainActivity
import com.screenlake.R
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.databinding.FragmentRegisterConfirmEmailBinding
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.services.util.CognitoErrorHelper
import com.screenlake.recorder.utilities.hideKeyboard
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.*
import timber.log.Timber

@AndroidEntryPoint
class RegisterConfirmEmailFragment : Fragment() {

    @Inject
    lateinit var amplifyRepository: AmplifyRepository

    @Inject
    lateinit var cloudAuthentication: CloudAuthentication

    private var isConfirmed = MutableLiveData<Boolean>()
    private var errorMsg = MutableLiveData<String>()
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

        binding.registerConfirmCodeNext.setOnClickListener {
            val code = binding.registerNameEmailFragmentCode.text?.toString()?.trim()
            if (!code.isNullOrBlank()) {
                hideKeyboard()
                if (ConstantSettings.IS_PRODUCTION) {
                    confirmSignUp(code)
                } else {
                    isConfirmed.postValue(true)
                }
                binding.registerConfirmCodeNext.text = getString(R.string.confirming)
            } else {
                binding.registerNameEmailFragmentCode.error =
                    getString(R.string.confirmation_failed_badly_formatted_code)
            }
        }

        binding.resendConfirmation.setOnClickListener {
            lifecycleScope.launch {
                handleUserNotConfirmed(amplifyRepository.email)

                binding.resendConfirmation.text = getString(R.string.confirm_email_code_sent)

                delay(3000)

                binding.resendConfirmation.text = getString(R.string.confirm_email_resend_capitalized)
            }
        }

        isConfirmed.observe(viewLifecycleOwner) {
            if (it) {
                lifecycleScope.launch {
                    binding.registerConfirmCodeNext.text = getString(R.string.confirmed)
                    delay(1500)

                    findNavController().navigate(R.id.registerLoadingFragment)
                }
            } else {
                binding.registerConfirmCodeNext.text = getString(R.string.confirm_cap)
                binding.registerNameEmailFragmentCode.error = errorMsg.value
            }
        }

        binding.registerConfirmEmailCodeCancel.setOnClickListener {
            hideKeyboard()
            cloudAuthentication.clearUserAuth()
            findNavController().navigate(R.id.closeRegisterWindow)
        }
    }

    private suspend fun handleUserNotConfirmed(email: String) {
        try {
            val result = com.amplifyframework.kotlin.core.Amplify.Auth.resendSignUpCode(email)
            Timber.tag("AuthQuickstart").d("Code was sent again: $result.")
        } catch (error: AuthException) {
            Timber.tag("AuthQuickstart").e("Failed to resend code: $error")
        }
    }

    fun confirmSignUp(confirmationCode: String) {
        val appContext = requireContext().applicationContext
        Amplify.Auth.confirmSignUp(
            amplifyRepository.email,
            confirmationCode,
            {
                Timber.d("Confirmed sign up: $it")
                isConfirmed.postValue(true)
            },
            {
                Timber.e("Failed to confirm sign up: $it")
                errorMsg.postValue(CognitoErrorHelper.getReadableMessage(appContext, it))
                isConfirmed.postValue(false)
            }
        )
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = FragmentRegisterConfirmEmailBinding.inflate(inflater, container, false)
        return binding.root
    }
}
