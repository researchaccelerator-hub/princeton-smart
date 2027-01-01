package com.screenlake.ui.fragments.onboarding

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.addCallback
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
import com.screenlake.ui.register.RegisterLoadingEffect
import com.screenlake.ui.register.RegisterLoadingViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** Registration: shown while the new account is set up. [RegisterLoadingViewModel] does the work. */
@AndroidEntryPoint
class RegisterLoadingFragment : Fragment() {

    private val viewModel: RegisterLoadingViewModel by viewModels()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // Back is off for the whole screen: the account is confirmed, so there is nothing to go
        // back to, and leaving during the setup pause would let the app-scoped setup save a
        // participant who had abandoned it. The screen always moves on by itself (setup done or
        // the timeout).
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { }

        viewModel.start()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.effects.collect { effect ->
                    when (effect) {
                        // Loading leaves the back stack: Back from info must not return to it.
                        RegisterLoadingEffect.OpenInfo -> findNavController().navigate(
                            R.id.screenlakeInfoFragment,
                            null,
                            navOptions { popUpTo(R.id.registerLoadingFragment) { inclusive = true } }
                        )
                    }
                }
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? =
        inflater.inflate(R.layout.fragment_register_loading, container, false)
}
