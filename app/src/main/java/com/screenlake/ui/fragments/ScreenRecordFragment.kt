package com.screenlake.ui.fragments

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.TransitionDrawable
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.databinding.DataBindingUtil
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.screenlake.MainActivity
import com.screenlake.R
import com.screenlake.data.database.dao.LogEventDao
import com.screenlake.data.database.dao.UserDao
import com.screenlake.data.database.entity.LogEventEntity
import com.screenlake.data.database.entity.ScreenshotZipEntity
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.RestrictedAppRepository
import com.screenlake.data.repository.RunState
import com.screenlake.data.repository.UploadProgress
import com.screenlake.databinding.FragmentScreenRecordBinding
import com.screenlake.di.DatabaseModule
import com.screenlake.recorder.authentication.CloudAuthentication
import com.screenlake.recorder.constants.ConstantSettings.ACTION_PAUSE_SERVICE
import com.screenlake.recorder.constants.ConstantSettings.ACTION_SHOW_RECORDING_FRAGMENT_IMM_RECORD
import com.screenlake.recorder.constants.ConstantSettings.ACTION_STOP_SERVICE
import com.screenlake.recorder.constants.ConstantSettings.RECORD_TRIGGERED
import com.screenlake.recorder.constants.ResearchConfig
import com.screenlake.recorder.screenshot.ScreenCollector
import com.screenlake.recorder.services.RecordingState
import com.screenlake.recorder.services.ScreenshotService
import com.screenlake.recorder.services.TouchAccessibilityService
import com.screenlake.recorder.services.UploadWorker
import com.screenlake.recorder.services.ZipFileWorker
import com.screenlake.recorder.utilities.AssetUtils
import com.screenlake.recorder.utilities.HardwareChecks
import com.screenlake.recorder.utilities.InviteCode
import com.screenlake.recorder.utilities.TimeUtility
import com.screenlake.recorder.viewmodels.MainViewModel
import com.screenlake.ui.record.ConfirmationCode
import com.screenlake.ui.record.RecordEffect
import com.screenlake.ui.record.RecordStatus
import com.screenlake.ui.record.RecordUiState
import com.screenlake.ui.record.RecordViewModel
import dagger.hilt.android.AndroidEntryPoint
import java.lang.ref.WeakReference
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import timber.log.Timber

@AndroidEntryPoint
class ScreenRecordFragment : Fragment(R.layout.fragment_screen_record) {

    @Inject
    lateinit var logEventDao: LogEventDao

    @Inject
    lateinit var captureState: CaptureStateRepository

    @Inject
    lateinit var userDao: UserDao

    @Inject
    lateinit var amplifyRepository: AmplifyRepository

    @Inject
    lateinit var cloudAuthentication: CloudAuthentication

    @Inject
    lateinit var screenCollector: ScreenCollector

    @Inject
    lateinit var restrictedAppRepository: RestrictedAppRepository

    private val mainViewModel: MainViewModel by activityViewModels()
    private val viewModel: RecordViewModel by viewModels()

    private lateinit var binding: FragmentScreenRecordBinding
    private var isRecording = false

    private var projection: MediaProjection? = null
    private lateinit var manager: MediaProjectionManager
    private var handler: Handler? = null
    private val holdDelayMillis = 750L
    private var isTouched = true
    private var isTouchedPause = true
    private val animator: ValueAnimator = ValueAnimator.ofFloat(1f, 1.2f)
    private val animPause = ValueAnimator.ofFloat(1f, 1.2f)
    private val MEDIA_PROJECTION_REQUEST_CODE = 1001

    interface MediaProjectionCallback {
        fun onMediaProjectionRequested()
        fun onMediaProjectionResult(resultCode: Int, data: Intent?)
    }

    private var mediaProjectionCallback: MediaProjectionCallback? = null
    private var restartProjection = false

    private val startMediaProjection = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            mediaProjectionCallback?.onMediaProjectionResult(result.resultCode, data)
            viewModel.onScreenCaptureAllowed(result.resultCode, data, restartProjection)
            // Opened only to restart screen sharing: done.
            if (restartProjection) activity?.finish()
        } else {
            viewModel.onScreenCaptureDenied()
        }
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        if (context is MediaProjectionCallback) {
            mediaProjectionCallback = context
        } else {
            throw RuntimeException("$context must implement MediaProjectionCallback")
        }
    }

    private fun startScreenRecordService(projectionData: Intent?) {
        Intent(requireContext(), ScreenshotService::class.java).apply {
            this.action = action
            putExtra("media_projection_data", projectionData)
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            ContextCompat.startForegroundService(requireContext(), this)
        }
    }

    private fun startServiceRecordingCoroutine() {
        // if the user cancelled screen cast permission projection will be null
        if (projection != null) {
            captureState.setRunning(true)

            lifecycleScope.launch { saveLog(RECORD_TRIGGERED, "true") }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Check if we should restart projection from arguments
        arguments?.let {
            restartProjection = it.getBoolean("restartProjection", false)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = inflater.inflate(R.layout.fragment_screen_record, container, false)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding = DataBindingUtil.bind(view)!!
        binding.fragment = this

        // If restarting, request media projection immediately
//        if (restartProjection) {
//            requestScreenCapture()
//        }

        Timber.d("Record Fragment created!")

        checkConnectionStatus()

        binding.button2.setOnClickListener {
            viewModel.onUploadClicked()
        }

        binding.buttonExplainerText.text = getString(R.string.hold_to_record)

        if (amplifyRepository.email.isBlank()) {
            lifecycleScope.launch {
                val user = withContext(Dispatchers.Default) { userDao.getUser() }
                if (!user.email.isNullOrBlank()) {
                    amplifyRepository.email = user.email ?: ""
                } else {
                    if (user.email == null) {
                        userDao.deleteUser()
                        MainActivity.isLoggedIn.postValue(false)
                    }
                    MainActivity.isLoggedIn.postValue(false)
                }
            }
        }

        if (viewModel.accessibilityPromptNeeded()) {
            val dialog =
                packageDialog(getString(R.string.disclaimer), Settings.ACTION_ACCESSIBILITY_SETTINGS)
            dialog.show()
        }

        mainViewModel.isOnPastOnBoarding(true)

        resizeViews()
        setOnTouchListenerRecord()
        setOnTouchListenerPause()

        manager =
            activity?.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        if (arguments?.getString("action") == ACTION_SHOW_RECORDING_FRAGMENT_IMM_RECORD) {
            viewModel.onRecordHeld(showingStop = false)
        }

        subscribeToObservers()
    }

    /**
     * Opens the system's screen sharing consent dialog. Runs in the started screen's effect
     * collector, and takes the shared gate only here, right before the launch, so a request made
     * while the participant left the screen holds nothing. The result or a failed launch releases it.
     */
    private fun launchScreenCapture() {
        val mediaProjectionManager = requireContext().getSystemService(
            Context.MEDIA_PROJECTION_SERVICE
        ) as MediaProjectionManager
        if (!viewModel.claimScreenCaptureGate()) {
            Timber.d("Screen capture consent dialog already open")
            return
        }
        mediaProjectionCallback?.onMediaProjectionRequested()
        try {
            startMediaProjection.launch(mediaProjectionManager.createScreenCaptureIntent())
        } catch (e: Exception) {
            viewModel.onScreenCaptureUnavailable()
            throw e
        }
    }

    private fun resizeViews() {
        val displayMetrics = DisplayMetrics()
        activity?.windowManager?.defaultDisplay?.getMetrics(displayMetrics)

        val barMargin = 10
        val boxTopBottomMargin = 20
        val height = displayMetrics.heightPixels
        val boxHeight = height / 8
        val width = displayMetrics.widthPixels - barMargin * 5

        // Resize boxOne and its text components
        val params1: ViewGroup.MarginLayoutParams =
            binding.boxOne.layoutParams as LinearLayout.LayoutParams
        params1.width = width / 3
        params1.topMargin = boxTopBottomMargin
        params1.bottomMargin = boxTopBottomMargin
        binding.boxOne.layoutParams = params1

        val textParams: ViewGroup.MarginLayoutParams =
            binding.textBoxOne.layoutParams as LinearLayout.LayoutParams
        textParams.width = width / 3
        binding.textBoxOne.layoutParams = textParams
        binding.textTopBoxOne.layoutParams = textParams

        // Resize boxTwo and its text components
        val params2: ViewGroup.MarginLayoutParams =
            binding.boxTwo.layoutParams as LinearLayout.LayoutParams
        params2.width = width / 3
        params2.topMargin = boxTopBottomMargin
        params2.bottomMargin = boxTopBottomMargin
        binding.boxTwo.layoutParams = params2

        binding.textBoxTwo.layoutParams = textParams
        binding.textTopBoxTwo.layoutParams = textParams

        // Resize boxThree and its text components
        val params3: ViewGroup.MarginLayoutParams =
            binding.boxThree.layoutParams as LinearLayout.LayoutParams
        params3.width = width / 3
        params3.topMargin = boxTopBottomMargin
        params3.bottomMargin = boxTopBottomMargin
        binding.boxThree.layoutParams = params3

        binding.textBoxThree.layoutParams = textParams
        binding.textTopBoxThree.layoutParams = textParams

        // Adjust margins for the bar between boxes
        val paramsBar1: ViewGroup.MarginLayoutParams =
            binding.boxOne.layoutParams as ViewGroup.MarginLayoutParams
        paramsBar1.leftMargin = barMargin
        paramsBar1.rightMargin = barMargin

        val paramsBar2: ViewGroup.MarginLayoutParams =
            binding.boxTwo.layoutParams as ViewGroup.MarginLayoutParams
        paramsBar2.leftMargin = barMargin
        paramsBar2.rightMargin = barMargin

        // Resize bar between boxOne and boxTwo
        val barParamsSize1: ViewGroup.MarginLayoutParams =
            binding.boxOneBar.layoutParams as LinearLayout.LayoutParams
        barParamsSize1.width = 5
        barParamsSize1.topMargin = 30
        barParamsSize1.bottomMargin = 30
        binding.boxOneBar.layoutParams = barParamsSize1

        // Resize bar between boxTwo and boxThree
        val barParamsSize2: ViewGroup.MarginLayoutParams =
            binding.boxTwoBar.layoutParams as LinearLayout.LayoutParams
        barParamsSize2.width = 5
        barParamsSize2.topMargin = 30
        barParamsSize2.bottomMargin = 30
        binding.boxTwoBar.layoutParams = barParamsSize2
    }

    override fun onResume() {
        super.onResume()
        cloudAuthentication.fetchCurrentAuthSession()
        viewModel.refreshConfirmationCode()
        lifecycleScope.launch {
            HardwareChecks.isConnectedAsync(WeakReference(requireContext()))
        }
    }

    private fun checkConnectionStatus(): Boolean = if (HardwareChecks.isConnected(requireContext())) {
        MainActivity.isWifiConnected.postValue(true)
        true
    } else {
        MainActivity.isWifiConnected.postValue(false)
        false
    }

    private fun wifiUIChange(isConnected: Boolean) {
        binding.statusBar.setBackgroundResource(if (isConnected) R.color.green else R.color.dark)
        binding.onlineStatus.setTextColor(
            resources.getColor(R.color.white)
        )
        binding.onlineStatus.text = if (isConnected) getString(R.string.online) else getString(R.string.offline)
    }

    private fun showPauseDialog() {
        val pauseMinuteOptions = listOf(1, 2, 4, 8, 10)
        val listItems = pauseMinuteOptions
            .map { resources.getQuantityString(R.plurals.pause_minutes, it, it) }
            .toTypedArray()
        val builder = AlertDialog.Builder(requireContext())
            .setTitle(R.string.pause_dialog_title)
            .setIcon(R.drawable.ic_pause_48px)
            .setSingleChoiceItems(listItems, -1) { _, i ->
                viewModel.onPauseLengthChosen(pauseMinuteOptions[i])
            }
            .setCancelable(false)
            .setPositiveButton(getString(R.string.done)) { _, _ -> viewModel.onPauseConfirmed() }
            .setNegativeButton(getString(R.string.cancel)) { dialog, _ -> dialog.cancel() }
            .create()
        builder.show()
    }

    private fun updateRecording(isRecording: Boolean) {
        this.isRecording = isRecording
    }

    /** The values this view has applied, so a return to the screen does not apply them again. */
    private var appliedRunning: Boolean? = null
    private var appliedPaused: Boolean? = null
    private var shownStatus: String? = null

    private fun subscribeToObservers() {
        appliedRunning = null
        appliedPaused = null
        shownStatus = null
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                viewModel.effects.collect(::handle)
            }
        }

        MainActivity.isWifiConnected.observe(
            viewLifecycleOwner,
            Observer {
                wifiUIChange(it)
            }
        )

        MainActivity.isLoggedIn.observe(
            viewLifecycleOwner,
            Observer {
                if (!it && MainActivity.isLoggedOut.value == true) {
                    cloudAuthentication.signOut(MainActivity.isLoggedOut)
                    // A stopped service no longer exists; sending it a Stop would create one just to
                    // stop it. The sign-out itself already cleared the recording state.
                    if (RecordingState.serviceAliveInProcess) viewModel.stop(signOut = true)
                    findNavController().navigate(R.id.loginFragment)
                }
            }
        )
    }

    private fun handle(effect: RecordEffect) {
        when (effect) {
            RecordEffect.AskForInviteCode -> showMissingIdDialog()

            RecordEffect.AskForUsageAccess -> showUsageAccessPrompt()

            RecordEffect.AskForScreenCapture -> launchScreenCapture()

            RecordEffect.ChoosePauseLength -> {
                triggerVibrateRecordOptions()
                showPauseDialog()
            }

            RecordEffect.Resumed -> {
                changeCancelToPause()
                triggerVibrateRecordOptions()
            }

            is RecordEffect.Message -> Toast.makeText(
                requireContext(),
                if (effect.arg == null) getString(effect.text) else getString(effect.text, effect.arg),
                if (effect.long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * Shows [state]. The record and pause buttons change only for a value this view has not
     * applied yet (their changes clear the button hint), and nothing changes for a value not set
     * yet (null), as with the LiveData observers this replaces.
     */
    private fun render(state: RecordUiState) {
        state.isRunning?.takeIf { it != appliedRunning }?.let {
            appliedRunning = it
            applyRunning(it)
        }
        state.isPaused?.takeIf { it != appliedPaused }?.let {
            appliedPaused = it
            binding.buttonExplainerText.text = ""
            if (it) changePauseToCancel() else changeCancelToPause()
        }
        val status = when (state.status) {
            null -> null
            RecordStatus.NOT_RECORDING -> getString(R.string.not_recording)
            RecordStatus.RECORDING -> getString(R.string.recording)
            RecordStatus.PAUSED -> state.pausedTimer
        }
        if (status != null && status != shownStatus) {
            shownStatus = status
            binding.explainerText.text = status
        }
        renderUploadProgress(state.upload)
        when (val code = state.confirmationCode) {
            ConfirmationCode.Loading -> Unit

            ConfirmationCode.NotSet -> binding.confirmationCodeText.text = getString(R.string.confirmation_code_not_set)

            is ConfirmationCode.Shown ->
                binding.confirmationCodeText.text = getString(R.string.confirmation_code_display, code.code)
        }
    }

    /** A counter not reported yet (null) leaves its view as it is. */
    private fun renderUploadProgress(progress: UploadProgress) {
        progress.uploadFractionComplete?.let { binding.determinateBar.progress = it.toInt() }
        progress.uploadedTotal?.let { binding.textBoxOne.text = count(it) }
        progress.lastBatchUploaded?.let { binding.textBoxThree.text = count(it) }
        progress.notUploaded?.let { binding.textBoxTwo.text = count(it) }
        progress.capturedThisRun?.let { binding.tvUpdates.text = count(it) }
    }

    private fun count(value: Int) = String.format(Locale.getDefault(), "%d", value)

    private fun applyRunning(running: Boolean) {
        val backgroundColorTransition = binding.loginFragmentRecordBack.background as TransitionDrawable
        updateRecording(running)
        binding.apply {
            if (running) {
                innerImage.setBackgroundResource(R.drawable.stop_button)
                if (innerImage.tag == "record_main") {
                    backgroundColorTransition.startTransition(CHANGE_BACKGROUND_ANIMATION_TIME)
                }
                innerImage.tag = "stop_main"
                buttonExplainerText.text = ""
            } else {
                innerImage.setBackgroundResource(R.drawable.record_main)
                if (innerImage.tag == "stop_main") {
                    backgroundColorTransition.reverseTransition(CHANGE_BACKGROUND_ANIMATION_TIME)
                }
                innerImage.tag = "record_main"
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setOnTouchListenerRecord() {
        setupTouchListener(
            view = binding.innerImage,
            enlargeAction = { enlargeButton(binding.innerImage) },
            alphaReset = { binding.innerImage.alpha = 1f },
            isTouchedFlag = { isTouched },
            setIsTouchedFlag = { isTouched = it },
            runnableAction = {
                binding.innerImage.alpha = 1f
                triggerVibrateRecordOptions()
                val showingStop = binding.innerImage.tag != "record_main"
                viewModel.onRecordHeld(showingStop)
                if (showingStop) {
                    binding.buttonExplainerText.text = ""
                    if (captureState.isPaused == true) {
                        changeCancelToPause()
                    }
                }
            },
            textUpdateAction = {
                binding.buttonExplainerText.text =
                    if (binding.screenRecordFragmentPause.tag ==
                        "play_main"
                    ) {
                        ""
                    } else {
                        getString(R.string.record_hold_to_record)
                    }
            }
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setOnTouchListenerPause() {
        setupTouchListener(
            view = binding.screenRecordFragmentPause,
            enlargeAction = { enlargeButtonPause(binding.screenRecordFragmentPause) },
            alphaReset = { binding.screenRecordFragmentPause.alpha = 1f },
            isTouchedFlag = { isTouchedPause },
            setIsTouchedFlag = { isTouchedPause = it },
            runnableAction = {
                viewModel.onPauseHeld(showingCancel = binding.screenRecordFragmentPause.tag != "pause_main")
            },
            textUpdateAction = {
                binding.buttonExplainerText.text =
                    if (binding.screenRecordFragmentPause.tag ==
                        "play_main"
                    ) {
                        getString(R.string.record_hold_to_cancel)
                    } else {
                        getString(R.string.record_hold_to_pause)
                    }
            }
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchListener(
        view: View,
        enlargeAction: () -> Unit,
        alphaReset: () -> Unit,
        isTouchedFlag: () -> Boolean,
        setIsTouchedFlag: (Boolean) -> Unit,
        runnableAction: () -> Unit,
        textUpdateAction: () -> Unit
    ) {
        view.setOnTouchListener { _, event ->
            val action = event?.action

            if (isTouchedFlag()) {
                handler = Handler(Looper.getMainLooper())
                val runnable = Runnable {
                    runnableAction()
                }
                enlargeAction()
                handler?.postDelayed(runnable, holdDelayMillis)
                setIsTouchedFlag(false)
                view.alpha = 0.5f
            }

            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                alphaReset()
                setIsTouchedFlag(true)
                textUpdateAction()
                handler?.removeCallbacksAndMessages(null)
                return@setOnTouchListener true
            }
            true
        }
    }

    private fun enlargeButton(image: ImageView) {
        animator.duration = holdDelayMillis
        animator.addUpdateListener { animation ->
            image.scaleX = animation.animatedValue as Float
            image.scaleY = animation.animatedValue as Float
        }

        animator.repeatCount = 0
        animator.repeatMode = ValueAnimator.REVERSE
        animator.start()
    }

    private fun enlargeButtonPause(image: ImageView) {
        animPause.duration = holdDelayMillis
        animPause.addUpdateListener { animation ->
            image.setScaleX(animation.animatedValue as Float)
            image.setScaleY(animation.animatedValue as Float)
        }
        animPause.repeatCount = 0
        animPause.repeatMode = ValueAnimator.REVERSE
        animPause.start()
    }

    private fun showUsageAccessPrompt() {
        packageDialog(
            getString(
                R.string.for_screenlake_to_work_properly_you_must_manually_permit_usage_access_this_is_so_we_can_stop_recording_data_sensitive_apps_for_privacy_reasons
            ),
            Settings.ACTION_USAGE_ACCESS_SETTINGS
        ).show()
    }

    private fun packageDialog(message: String, action: String): androidx.appcompat.app.AlertDialog =
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.screenlake))
            .setMessage((message))
            .setIcon(R.drawable.logo_just_square_small)
            .setPositiveButton(getString(R.string.agree)) { _, _ ->

                val intent = Intent(action)
                startActivity(intent)
            }
            .setNegativeButton(getString(R.string.not_now)) { dialogInterface, _ ->
                dialogInterface.cancel()
            }
            .create()

    private fun triggerVibrateRecordOptions() {
        val vibe = activity?.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        vibe.vibrate(150)
    }

    private fun changePauseToCancel() {
        binding.screenRecordFragmentPause.setImageResource(R.drawable.cancel_48px)
        binding.screenRecordFragmentPause.tag = "play_main"
    }

    private fun changeCancelToPause() {
        binding.screenRecordFragmentPause.setImageResource(R.drawable.ic_pause_48px)
        binding.screenRecordFragmentPause.tag = "pause_main"
    }

    private suspend fun saveLog(event: String, msg: String) {
        logEventDao.saveException(
            LogEventEntity(event, msg, amplifyRepository.email)
        )
    }

    private fun showMissingIdDialog() {
        // Get the layout inflater
        val context = this@ScreenRecordFragment.requireContext()
        val inflater = context.getSystemService(Context.LAYOUT_INFLATER_SERVICE) as LayoutInflater
        val dialogView = inflater.inflate(R.layout.dialog_missing_id, null)

        // Get the EditText from the inflated view
        val codeEditText = dialogView.findViewById<EditText>(R.id.codeEditText)
        codeEditText.filters = arrayOf(InviteCode.lengthFilter())

        // Build the dialog
        val builder = AlertDialog.Builder(context)
            .setTitle(R.string.missing_id_title)
            .setMessage(getString(R.string.missing_invite_code_message, ResearchConfig.INVITE_CODE_LENGTH))
            .setPositiveButton(R.string.common_continue) { dialog, _ ->
                viewModel.onInviteCodeEntered(codeEditText.text.toString())
                dialog.dismiss()
            }
            .setNegativeButton(R.string.common_cancel) { dialog, _ ->
                dialog.dismiss()
            }
            .setView(dialogView)

        // Show the dialog
        builder.create().show()
    }

    companion object {
        private const val CHANGE_BACKGROUND_ANIMATION_TIME = 350

        fun newInstance(): ScreenRecordFragment = ScreenRecordFragment()
    }
}
