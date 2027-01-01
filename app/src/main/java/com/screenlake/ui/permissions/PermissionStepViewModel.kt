package com.screenlake.ui.permissions

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import com.screenlake.R
import com.screenlake.recorder.utilities.PermissionChecks
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

/** What an onboarding permission screen shows. */
data class PermissionStepUiState(val granted: Boolean = false) {
    @get:StringRes
    val buttonLabel: Int get() = if (granted) R.string.next else R.string.grant_access
}

sealed interface PermissionStepEffect {
    /** Granted: go to the next onboarding step. */
    data object Continue : PermissionStepEffect

    /** Not granted: ask for it (explain, then open the system settings page). */
    data object RequestAccess : PermissionStepEffect
}

/**
 * One onboarding step that needs special access (AC-1557 step 5.1). The access is granted in
 * system settings, outside the app, so it is checked again each time the screen resumes.
 */
abstract class PermissionStepViewModel(private val isGranted: () -> Boolean) : ViewModel() {

    private val _state = MutableStateFlow(PermissionStepUiState(isGranted()))
    val state: StateFlow<PermissionStepUiState> = _state.asStateFlow()

    private val _effects = Channel<PermissionStepEffect>(Channel.BUFFERED)
    val effects: Flow<PermissionStepEffect> = _effects.receiveAsFlow()

    /** The screen is back in front, maybe from the settings page: check the access again. */
    fun refresh() {
        _state.value = PermissionStepUiState(isGranted())
    }

    fun onNextClicked() {
        refresh()
        _effects.trySend(
            if (_state.value.granted) PermissionStepEffect.Continue else PermissionStepEffect.RequestAccess
        )
    }
}

/** Usage access, so the app can tell which app is in front. */
@HiltViewModel
class UsageAccessViewModel @Inject constructor(checks: PermissionChecks) :
    PermissionStepViewModel(checks::hasUsageAccess)

/** The battery optimization exemption, so recording keeps running in the background. */
@HiltViewModel
class PowerAccessViewModel @Inject constructor(checks: PermissionChecks) :
    PermissionStepViewModel(checks::isIgnoringBatteryOptimizations)

/** The accessibility service, the last onboarding step before the home screen. */
@HiltViewModel
class AccessibilityAccessViewModel @Inject constructor(checks: PermissionChecks) :
    PermissionStepViewModel(checks::isAccessibilityServiceEnabled)
