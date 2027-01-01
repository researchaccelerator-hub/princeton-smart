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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** What the restricted apps screen shows. */
data class RestrictedAppsUiState(
    val loading: Boolean = true,
    /** Installed apps, by name, as saved; a checked box means the app is recorded. */
    val apps: List<RestrictedApp> = emptyList(),
    /** Apps whose toggle is being saved; their switches are disabled meanwhile. */
    val savingPackages: Set<String> = emptySet()
)

sealed interface RestrictedAppsEffect {
    /** A toggle could not be saved; the switch is back to the saved value. */
    data object SaveFailed : RestrictedAppsEffect
}

/**
 * The restricted apps screen (AC-1557 step 5.1): the installed apps, each with a switch for whether
 * it is recorded. The list shows only the saved rows; a switch is disabled while its toggle saves.
 */
@HiltViewModel
class RestrictedAppsViewModel @Inject constructor(
    private val repository: RestrictedAppRepository,
    private val appIcons: AppIcons,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : ViewModel() {

    private val _state = MutableStateFlow(RestrictedAppsUiState())
    val state: StateFlow<RestrictedAppsUiState> = _state.asStateFlow()

    private val _effects = Channel<RestrictedAppsEffect>(Channel.BUFFERED)
    val effects: Flow<RestrictedAppsEffect> = _effects.receiveAsFlow()

    /** The saved rows, as last read. */
    private var saved: List<RestrictedApp>? = null

    /** Packages whose toggle is being saved: their switches are off until it finishes. Main thread only. */
    private val saving = mutableSetOf<String>()

    /** Icons by package, null for none, loaded once: looking them up is slow. Guarded by itself. */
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
            // collectLatest: a newer reading cancels the mapping of an older one still loading
            // icons, so an older reading can never land after a newer one.
            repository.allApps.collectLatest { rows ->
                saved = withContext(ioDispatcher) { rowsToShow(rows) }
                publish()
            }
        }
    }

    /**
     * Switches whether [app] is recorded. The switch shows only the saved value: it is disabled
     * while the save runs (a local write, so briefly) and the saved row then shows the change.
     */
    fun onAppToggled(app: RestrictedApp) {
        val packageName = app.packageName ?: return
        if (packageName in saving) return
        val current = saved?.firstOrNull { it.packageName == packageName } ?: return
        val toggled = current.copy(isUserRestricted = !current.isUserRestricted)
        saving += packageName
        publish()
        viewModelScope.launch {
            val savedOk = try {
                repository.saveUserRestriction(toggled)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Could not save the app's restriction")
                false
            } finally {
                saving -= packageName
            }
            publish()
            if (!savedOk) _effects.send(RestrictedAppsEffect.SaveFailed)
        }
    }

    /** Shows the saved rows, with the switches being saved disabled. */
    private fun publish() {
        val rows = saved ?: return
        _state.value = RestrictedAppsUiState(
            loading = false,
            apps = rows.map { app -> if (app.packageName in saving) app.copy(isSaving = true) else app },
            savingPackages = saving.toSet()
        )
    }

    /**
     * Apps that have an icon, one per icon, without this app, by name. As before: an app without
     * an icon (not installed any more) or sharing another's is left out.
     */
    private fun rowsToShow(rows: List<RestrictedAppPersistentEntity>): List<RestrictedApp> = rows
        .filter { it.packageName != BuildConfig.APPLICATION_ID }
        .mapNotNull { row ->
            val packageName = row.packageName
            val icon = iconFor(packageName) ?: return@mapNotNull null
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

    /**
     * The app's icon, looked up once per screen. A missing one (an uninstalled app) is kept too,
     * so it is not looked up again on every reading of the rows.
     */
    private fun iconFor(packageName: String): Drawable? = synchronized(icons) {
        if (icons.containsKey(packageName)) {
            icons[packageName]
        } else {
            appIcons.icon(packageName).also { icons[packageName] = it }
        }
    }

    private companion object {
        const val TAG = "RestrictedAppsViewModel"
    }
}
