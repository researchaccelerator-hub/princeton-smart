package com.screenlake.ui.fragments

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.preference.PreferenceManager
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.preference.*
import com.screenlake.MainActivity
import com.screenlake.R
import com.screenlake.data.repository.AccountRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.constants.ConstantSettings.SCREENSHOT_MAPPING
import com.screenlake.recorder.constants.ResearchConfig
import com.screenlake.recorder.services.RecordingState
import com.screenlake.recorder.services.ScreenshotService
import com.screenlake.recorder.utilities.SendLogsHelper
import com.screenlake.recorder.viewmodels.MainViewModel
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlin.collections.get
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

@AndroidEntryPoint
class SettingsFragment : PreferenceFragmentCompat() {

    @Inject
    lateinit var accountRepository: AccountRepository

    @Inject
    lateinit var userRepository: UserRepository

    @Inject
    lateinit var logRepository: LogRepository

    @Inject
    lateinit var cloudAuthentication: CloudAuthentication

    @Inject
    lateinit var captureState: CaptureStateRepository

    private val mainViewModel: MainViewModel by activityViewModels()

    private lateinit var dialog: AlertDialog

    private val preferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            initSummary(preferenceScreen)

            // Propagate settings to the service
            when (key) {
                getString(R.string.fps) -> {
                    val framesPerSecond = prefs.getString(key, "0.2")?.toDoubleOrNull()
                    captureState.setScreenshotInterval(SCREENSHOT_MAPPING[framesPerSecond])
                }

                getString(R.string.limit_data_usage) -> {
                    captureState.setUploadOverWifi(prefs.getBoolean(key, true))
                }

                getString(R.string.limit_power_usage) -> {
                    captureState.setUploadOverPower(prefs.getBoolean(key, false))
                }

                getString(R.string.payment_handle) -> {
                    handlePaymentHandlePreference(prefs)
                }

                getString(R.string.payment_handle_type) -> {
                    handlePaymentHandleTypePreference(prefs)
                }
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

        // Handle back press
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // Custom back button handling if needed
                }
            }
        )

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
                showSignOutDialog()
                true
            }

        findPreference<Preference>("send_logs")?.apply {
            isVisible = ResearchConfig.SEND_LOGS_ENABLED
            onPreferenceClickListener = Preference.OnPreferenceClickListener {
                sendLogs()
                true
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)
        val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        val paymentType = prefs.getString(getString(R.string.payment_handle_type), null)
        findPreference<Preference>(getString(R.string.payment_handle))?.isEnabled =
            !paymentType.isNullOrBlank()
    }

    /**
     * Sets the user as logged out in the shared preferences.
     */
    private fun setUserLoggedOut() {
        val sharedPref = activity?.getPreferences(Context.MODE_PRIVATE) ?: return
        with(sharedPref.edit()) {
            putBoolean(getString(R.string.is_signed_out), true)
            apply()
        }
    }

    /**
     * Signs out the user and navigates to the login or registration screen.
     */
    private fun signOutUser(deleteLocalData: Boolean) = lifecycleScope.launch {
        cloudAuthentication.signOut(MainActivity.isLoggedOut)
        MainActivity.isLoggedIn.postValue(false)

        RecordingState.clearForSignOut(requireContext())
        // Only reach a service that is running. A Stop ends the service, and startService() on a
        // stopped one would create it again just to stop it, saving an empty session and trying
        // a foreground start without screen sharing consent. clearForSignOut covers that case.
        if (RecordingState.serviceAliveInProcess) {
            sendCommandToRecordService(ConstantSettings.ACTION_STOP_SERVICE, signOut = true)
        }
        setUserLoggedOut()
        if (deleteLocalData) {
            async { clearPhone() }.await()
        } else {
            // Keeps data and records who it belongs to; the same account signing in again
            // uploads it, a different account wipes it after a warning.
            accountRepository.signOutKeepingData(
                runCatching {
                    userRepository.getUser()
                }.getOrNull()
            )
            logRepository.saveLog("MANUAL_LOGOUT_DATA_RETAINED", "")
        }

        delay(2000L)
        dialog.dismiss()

        fragmentManager?.apply {
            val first = getBackStackEntryAt(0)
            first?.id?.let { popBackStack(it, FragmentManager.POP_BACK_STACK_INCLUSIVE) }
        }

        mainViewModel.isOnPastOnBoarding(false)
        findNavController().navigate(if (deleteLocalData) R.id.registerOrLoginFragment else R.id.loginFragment)
    }

    /**
     * Displays a sign-out confirmation dialog to the user.
     */
    private fun showSignOutDialog() {
        AlertDialog.Builder(requireContext())
            .setIcon(android.R.drawable.ic_dialog_alert)
            .setTitle(R.string.logout)
            .setMessage(R.string.logout_choice_message)
            .setNeutralButton(R.string.sign_out_keep_data) { _, _ ->
                startLoadingDialog()
                signOutUser(deleteLocalData = false)
            }
            .setPositiveButton(R.string.delete_data_and_sign_out) { _, _ -> showDeleteDataConfirmation() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showDeleteDataConfirmation() {
        AlertDialog.Builder(requireContext())
            .setIcon(android.R.drawable.ic_dialog_alert)
            .setTitle(R.string.delete_data_and_sign_out)
            .setMessage(R.string.delete_data_logout_confirmation)
            .setPositiveButton(R.string.delete_data_and_sign_out) { _, _ ->
                startLoadingDialog()
                signOutUser(deleteLocalData = true)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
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
     * Clears phone data using the GenOp repository.
     */
    private suspend fun clearPhone() {
        accountRepository.clearPhone()
    }

    /**
     * Sends a command to the ScreenshotService to perform a specific action.
     *
     * @param action The action string to be sent.
     */
    private fun sendCommandToRecordService(action: String, signOut: Boolean = false) {
        Intent(requireContext(), ScreenshotService::class.java).apply {
            this.action = action
            if (signOut) putExtra(ScreenshotService.EXTRA_SIGN_OUT, true)
            requireContext().startService(this)
        }
    }

    /**
     * Starts a loading dialog when an operation is in progress.
     */
    private fun startLoadingDialog() {
        val builder = AlertDialog.Builder(activity)
        val inflater = layoutInflater
        builder.setView(inflater.inflate(R.layout.loading, null))
        builder.setCancelable(true)
        dialog = builder.create()
        dialog.show()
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
