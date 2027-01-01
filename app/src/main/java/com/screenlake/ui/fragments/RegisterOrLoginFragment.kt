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
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import com.screenlake.R
import com.screenlake.databinding.LoginOrRegisterBinding
import com.screenlake.recorder.services.AuthRecoveryCoordinator
import com.screenlake.recorder.viewmodels.UserViewModel
import com.screenlake.ui.register.RegistrationSetup
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class RegisterOrLoginFragment : Fragment() {

    private var _binding: LoginOrRegisterBinding? = null
    private val binding get() = _binding!!

    private val userModel: UserViewModel by viewModels()

    @Inject
    lateinit var registrationSetup: RegistrationSetup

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

        // The view's scope: the wait below can be long, and the routing touches the view.
        viewLifecycleOwner.lifecycleScope.launch {
            // Login and registration change the account, so they are offered only once a
            // registration's setup still running in this process (a new activity, say) has
            // finished or been stopped. Until then the choice stays hidden, as while routing.
            registrationSetup.finishOrStop()
            if (AuthRecoveryCoordinator.isPending(requireContext())) {
                // Signed out by upload recovery: the participant only needs to sign in again.
                findNavController().navigate(R.id.loginFragment)
            } else if (userModel.userExist()) {
                findNavController().navigate(R.id.screenRecordFragment)
            } else {
                binding.loginLayout.visibility = View.VISIBLE
            }
        }

        binding.sendToLoginButton.setOnClickListener {
            findNavController().navigate(R.id.loginFragment)
        }

        binding.sendToRegisterButton.setOnClickListener {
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
