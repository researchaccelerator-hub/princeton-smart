package com.screenlake.ui.restricted

import android.graphics.drawable.Drawable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.screenlake.BuildConfig
import com.screenlake.data.database.entity.RestrictedAppPersistentEntity
import com.screenlake.data.model.RestrictedApp
import com.screenlake.data.repository.RestrictedAppRepository
import com.screenlake.di.IoDispatcher
import com.screenlake.recorder.utilities.AppIcons
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** What the restricted apps screen shows. */
data class RestrictedAppsUiState(
    val loading: Boolean = true,
    /** Installed apps, by name; a checked box means the app is recorded. */
    val apps: List<RestrictedApp> = emptyList()
)

/**
 * The restricted apps screen (AC-1557 step 5.1): the installed apps, each with a switch for whether
 * it is recorded. The list follows the saved rows, so it stays right after each toggle.
 */
@HiltViewModel
class RestrictedAppsViewModel @Inject constructor(
    private val repository: RestrictedAppRepository,
    private val appIcons: AppIcons,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : ViewModel() {

    private val _state = MutableStateFlow(RestrictedAppsUiState())
    val state: StateFlow<RestrictedAppsUiState> = _state.asStateFlow()

    /** Icons by package, loaded once: looking them up is slow. */
    private val icons = mutableMapOf<String, Drawable?>()

    init {
        viewModelScope.launch {
            try {
                // Adds apps installed since the list was last saved.
                withContext(ioDispatcher) { repository.insertRestrictedApps() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Could not add newly installed apps to the list")
            }
            repository.allApps.collect { rows ->
                val apps = withContext(ioDispatcher) { rowsToShow(rows) }
                _state.value = RestrictedAppsUiState(loading = false, apps = apps)
            }
        }
    }

    /**
     * Switches whether [app] is recorded. The screen changes at once; the saved row, and from it the
     * capture filter, follow in order (see [RestrictedAppRepository.saveUserRestriction]).
     */
    fun onAppToggled(app: RestrictedApp) {
        val current = _state.value.apps.firstOrNull { it.packageName == app.packageName } ?: return
        val toggled = current.copy(isUserRestricted = !current.isUserRestricted)
        _state.update { state ->
            state.copy(apps = state.apps.map { if (it.packageName == toggled.packageName) toggled else it })
        }
        viewModelScope.launch {
            try {
                repository.saveUserRestriction(toggled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Could not save the app's restriction")
            }
        }
    }

    /**
     * Apps that have an icon, one per icon, without this app, by name. As before: an app without
     * an icon (not installed any more) or sharing another's is left out.
     */
    private fun rowsToShow(rows: List<RestrictedAppPersistentEntity>): List<RestrictedApp> = rows
        .filter { it.packageName != BuildConfig.APPLICATION_ID }
        .mapNotNull { row ->
            val packageName = row.packageName
            val icon = icons.getOrPut(packageName) { appIcons.icon(packageName) } ?: return@mapNotNull null
            RestrictedApp(
                packageName,
                name = row.appName,
                isUserRestricted = row.isUserRestricted,
                authOverride = row.authOverride,
                isAuthRestricted = row.isAuthRestricted,
                iconDrawable = icon,
                id = row.id
            )
        }
        .distinctBy { it.iconDrawable }
        .sortedBy { it.name }

    private companion object {
        const val TAG = "RestrictedAppsViewModel"
    }
}
