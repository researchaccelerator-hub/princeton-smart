package com.screenlake.ui.fragments.onboarding

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.text.Html
import android.text.method.LinkMovementMethod
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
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
import com.screenlake.databinding.FragmentNameEmailRegisterBinding
import com.screenlake.recorder.constants.ResearchConfig
import com.screenlake.recorder.utilities.InviteCode
import com.screenlake.ui.register.RegisterEmailEffect
import com.screenlake.ui.register.RegisterEmailUiState
import com.screenlake.ui.register.RegisterEmailViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** Registration: email, invite code and terms. Renders [RegisterEmailViewModel]'s state. */
@AndroidEntryPoint
class RegisterNameEmailFragment : Fragment() {

    private val viewModel: RegisterEmailViewModel by viewModels()

    private var _binding: FragmentNameEmailRegisterBinding? = null
    private val binding get() = checkNotNull(_binding) { "View binding used outside onCreateView..onDestroyView" }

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
            viewModel.onCloseClicked()
            findNavController().navigate(R.id.closeRegisterWindow)
        }

        val htmlText = getString(R.string.agreement_text)
        binding.termsAndPrivacy.text = Html.fromHtml(htmlText, Html.FROM_HTML_MODE_COMPACT)
        binding.termsAndPrivacy.movementMethod = LinkMovementMethod.getInstance()

        binding.loginPanelConfirmationlFragmentEmail.filters = arrayOf(InviteCode.lengthFilter())
        binding.loginPanelConfirmationlFragmentEmail.doOnTextChanged { text, _, _, _ ->
            viewModel.onCodeChanged(text.toString())
            // Typing clears the field's error, and an equal state is not emitted again: re-render.
            render(viewModel.state.value)
        }
        binding.registerNameEmailFragmentEmail.doOnTextChanged { text, _, _, _ ->
            viewModel.onEmailChanged(text.toString())
        }

        binding.registerNameEmailFragmentNext.setOnClickListener {
            hideKeyboard()
            viewModel.onNextClicked(
                email = binding.registerNameEmailFragmentEmail.text.toString(),
                code = binding.loginPanelConfirmationlFragmentEmail.text?.toString().orEmpty(),
                termsAccepted = bothTermsAccepted()
            )
        }

        binding.checkBox1.setOnClickListener { viewModel.onTermsChanged(bothTermsAccepted()) }
        binding.checkBox2.setOnClickListener { viewModel.onTermsChanged(bothTermsAccepted()) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.effects.collect(::handle) }
            }
        }
    }

    private fun bothTermsAccepted() = binding.checkBox1.isChecked && binding.checkBox2.isChecked

    private fun render(state: RegisterEmailUiState) {
        binding.registerNameEmailFragmentNext.text = getString(state.nextLabel)
        binding.registerNameEmailFragmentNext.isEnabled = state.nextEnabled
        binding.registerNameEmailFragmentEmail.error = state.emailError?.let(::getString)
        binding.loginPanelConfirmationlFragmentEmail.error =
            state.codeError?.let { getString(it, ResearchConfig.INVITE_CODE_LENGTH) }
    }

    private fun handle(effect: RegisterEmailEffect) {
        when (effect) {
            // Each registration step leaves the back stack as it moves on.
            RegisterEmailEffect.OpenPassword -> findNavController().navigate(
                R.id.registerConfirmPassword,
                null,
                navOptions { popUpTo(R.id.registerNameEmailFragment) { inclusive = true } }
            )
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentNameEmailRegisterBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun Fragment.hideKeyboard() {
        view?.let { activity?.hideKeyboard(it) }
    }

    private fun Context.hideKeyboard(view: View) {
        val inputMethodManager = getSystemService(Activity.INPUT_METHOD_SERVICE) as InputMethodManager
        inputMethodManager.hideSoftInputFromWindow(view.windowToken, 0)
    }
}
