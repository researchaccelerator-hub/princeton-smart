package com.screenlake.ui.fragments

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.addCallback
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceManager
import com.screenlake.R
import com.screenlake.recorder.constants.ResearchConfig
import com.screenlake.recorder.utilities.SendLogsHelper
import com.screenlake.recorder.viewmodels.MainViewModel
import com.screenlake.ui.settings.SettingsEffect
import com.screenlake.ui.settings.SettingsUiState
import com.screenlake.ui.settings.SettingsViewModel
import com.screenlake.ui.settings.SignOutDialog
import com.screenlake.ui.settings.SignedOutDestination
import com.screenlake.ui.settings.shouldShowSignOutError
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber

/** Settings. Sign-out and passing settings to the service live in [SettingsViewModel]. */
@AndroidEntryPoint
class SettingsFragment : PreferenceFragmentCompat() {

    private val viewModel: SettingsViewModel by viewModels()
    private val mainViewModel: MainViewModel by activityViewModels()

    /** The sign-out dialog on screen, and which one it is. */
    private var signOutDialog: AlertDialog? = null
    private var shownDialog: SignOutDialog? = null
    private var loadingDialog: AlertDialog? = null
    private var errorDialog: AlertDialog? = null

    /** The failure whose error was last shown, from [SettingsUiState.signOutFailures]. */
    private var shownFailure = 0

    private val preferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            initSummary(preferenceScreen)
            // Propagate settings to the service
            when (key) {
                getString(R.string.fps) -> viewModel.onScreenshotRateChanged(prefs.getString(key, "0.2"))

                getString(R.string.limit_data_usage) ->
                    viewModel.onUploadOverWifiOnlyChanged(prefs.getBoolean(key, true))

                getString(R.string.limit_power_usage) ->
                    viewModel.onUploadWhileChargingOnlyChanged(prefs.getBoolean(key, false))

                getString(R.string.payment_handle) -> handlePaymentHandlePreference(prefs)

                getString(R.string.payment_handle_type) -> handlePaymentHandleTypePreference(prefs)
            }
        }

    override fun onResume() {
        super.onResume()
        PreferenceManager.getDefaultSharedPreferences(requireContext())
            .registerOnSharedPreferenceChangeListener(preferenceChangeListener)
    }

    override fun onPause() {
        super.onPause()
        PreferenceManager.getDefaultSharedPreferences(requireContext())
            .unregisterOnSharedPreferenceChangeListener(preferenceChangeListener)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.preference, rootKey)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        initSummary(preferenceScreen)

        // Back does nothing here, as before.
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) { }

        val paymentType = PreferenceManager.getDefaultSharedPreferences(requireContext())
            .getString(getString(R.string.payment_handle_type), null)
        findPreference<Preference>(getString(R.string.payment_handle))?.isEnabled = !paymentType.isNullOrBlank()

        findPreference<Preference>("apps_being_recorded")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                findNavController().navigate(R.id.rescrictedAppFragment)
                true
            }
        findPreference<Preference>("about_this_study")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                findNavController().navigate(R.id.participantInfoFragment)
                true
            }
        findPreference<Preference>("Logout")?.onPreferenceClickListener =
            Preference.OnPreferenceClickListener {
                viewModel.onLogoutClicked()
                true
            }
        findPreference<Preference>("send_logs")?.apply {
            isVisible = ResearchConfig.SEND_LOGS_ENABLED
            onPreferenceClickListener = Preference.OnPreferenceClickListener {
                sendLogs()
                true
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.effects.collect(::handle) }
            }
        }
    }

    private fun render(state: SettingsUiState) {
        if (state.dialog != shownDialog) {
            closeSignOutDialog()
            state.dialog?.let(::showSignOutDialog)
        }
        if (shouldShowSignOutError(state, dialogShowing = errorDialog != null, shownFailure = shownFailure)) {
            errorDialog?.dismiss()
            shownFailure = state.signOutFailures
            errorDialog = AlertDialog.Builder(requireContext())
                .setIcon(android.R.drawable.ic_dialog_alert)
                .setTitle(R.string.logout)
                .setMessage(R.string.sign_out_failed)
                .setPositiveButton(R.string.retry) { _, _ -> viewModel.onRetrySignOut() }
                .setNegativeButton(R.string.cancel) { _, _ -> viewModel.onSignOutErrorDismissed() }
                .setOnCancelListener { viewModel.onSignOutErrorDismissed() }
                .create()
                .apply {
                    // However it closes, it is gone: a later failure shows a new one.
                    setOnDismissListener { if (errorDialog === this) errorDialog = null }
                    show()
                }
        } else if (state.failedSignOutDeletingData == null) {
            errorDialog?.dismiss()
            errorDialog = null
        }
        if (!state.signingOut) {
            loadingDialog?.dismiss()
            loadingDialog = null
        }
        if (state.signingOut && loadingDialog == null) {
            loadingDialog = AlertDialog.Builder(requireContext())
                .setView(layoutInflater.inflate(R.layout.loading, null))
                .setCancelable(false)
                .show()
        }
    }

    private fun handle(effect: SettingsEffect) {
        when (effect) {
            is SettingsEffect.SignedOut -> {
                setUserLoggedOut()
                loadingDialog?.dismiss()
                loadingDialog = null
                parentFragmentManager.apply {
                    if (backStackEntryCount > 0) {
                        popBackStack(getBackStackEntryAt(0).id, FragmentManager.POP_BACK_STACK_INCLUSIVE)
                    }
                }
                mainViewModel.isOnPastOnBoarding(false)
                findNavController().navigate(
                    when (effect.destination) {
                        SignedOutDestination.LOGIN -> R.id.loginFragment
                        SignedOutDestination.CHOOSER -> R.id.registerOrLoginFragment
                    }
                )
            }
        }
    }

    private fun showSignOutDialog(dialog: SignOutDialog) {
        val builder = AlertDialog.Builder(requireContext()).setIcon(android.R.drawable.ic_dialog_alert)
        when (dialog) {
            SignOutDialog.CHOICE ->
                builder
                    .setTitle(R.string.logout)
                    .setMessage(R.string.logout_choice_message)
                    .setNeutralButton(R.string.sign_out_keep_data) { _, _ -> viewModel.onKeepDataChosen() }
                    .setPositiveButton(R.string.delete_data_and_sign_out) { _, _ -> viewModel.onDeleteDataChosen() }
                    .setNegativeButton(R.string.cancel, null)

            SignOutDialog.CONFIRM_DELETE ->
                builder
                    .setTitle(R.string.delete_data_and_sign_out)
                    .setMessage(R.string.delete_data_logout_confirmation)
                    .setPositiveButton(R.string.delete_data_and_sign_out) { _, _ -> viewModel.onDeleteConfirmed() }
                    .setNegativeButton(R.string.cancel, null)
        }
        shownDialog = dialog
        signOutDialog = builder
            .setOnDismissListener { viewModel.onDialogDismissed(dialog) }
            .show()
    }

    /** Closes the dialog on screen without it counting as a dismissal by the participant. */
    private fun closeSignOutDialog() {
        signOutDialog?.apply {
            setOnDismissListener(null)
            dismiss()
        }
        signOutDialog = null
        shownDialog = null
    }

    override fun onDestroyView() {
        // The ViewModel keeps which dialog is open; it is shown again with the new view.
        closeSignOutDialog()
        loadingDialog?.dismiss()
        loadingDialog = null
        errorDialog?.dismiss()
        errorDialog = null
        shownFailure = 0
        super.onDestroyView()
    }

    /**
     * Sets the user as logged out in the activity's preferences. Nothing reads this flag today;
     * it is kept as it was.
     */
    private fun setUserLoggedOut() {
        val sharedPref = activity?.getPreferences(Context.MODE_PRIVATE) ?: return
        with(sharedPref.edit()) {
            putBoolean(getString(R.string.is_signed_out), true)
            apply()
        }
    }

    /**
     * Builds the log export file and hands it to the OS share sheet.
     */
    private fun sendLogs() {
        try {
            val context = requireContext()
            val file = SendLogsHelper.buildLogFile(context)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                if (ResearchConfig.SEND_LOGS_DESTINATION_EMAIL.isNotBlank()) {
                    putExtra(Intent.EXTRA_EMAIL, arrayOf(ResearchConfig.SEND_LOGS_DESTINATION_EMAIL))
                }
                putExtra(
                    Intent.EXTRA_SUBJECT,
                    getString(R.string.settings_send_logs_subject, getString(R.string.log_export_label))
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.pref_send_logs_title)))
        } catch (e: Exception) {
            Timber.tag("SettingsFragment").e(e, "Failed to send logs")
            Toast.makeText(
                requireContext(),
                getString(R.string.settings_send_logs_failed, e.message.orEmpty()),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * Initializes summaries for each preference in the group.
     *
     * @param preference The preference group or individual preference.
     */
    private fun initSummary(preference: Preference) {
        if (preference is PreferenceGroup) {
            for (i in 0 until preference.preferenceCount) {
                initSummary(preference.getPreference(i))
            }
        } else {
            updatePrefSummary(preference)
        }
    }

    /**
     * Updates the summary for a given preference.
     *
     * @param preference The preference whose summary needs to be updated.
     */
    private fun updatePrefSummary(preference: Preference) {
        when (preference) {
            is ListPreference -> preference.summary = preference.entry

            is EditTextPreference -> {
                preference.summary =
                    if (preference.title.toString().contains("password", ignoreCase = true)) {
                        "******"
                    } else {
                        preference.text
                    }
            }

            is MultiSelectListPreference -> {
                // Add handling if necessary
            }
        }
    }

    /**
     * Handles the payment handle preference update.
     */
    private fun handlePaymentHandlePreference(prefs: SharedPreferences) {
        val prefKey = prefs.getString(getString(R.string.payment_handle_type), "")
        if (!prefKey.isNullOrBlank()) {
            // Firebase operations (if needed)
        } else {
            findPreference<Preference>(getString(R.string.payment_handle))?.isEnabled = false
        }
    }

    /**
     * Handles the payment handle type preference update.
     */
    private fun handlePaymentHandleTypePreference(prefs: SharedPreferences) {
        val prefKey = prefs.getString(getString(R.string.payment_handle_type), "")
        if (!prefKey.isNullOrBlank()) {
            findPreference<Preference>(getString(R.string.payment_handle))?.isEnabled = true
        } else {
            prefs.edit().putString(getString(R.string.payment_handle), "").apply()
            initSummary(preferenceScreen)
            findPreference<Preference>(getString(R.string.payment_handle))?.isEnabled = false
        }
    }
}
