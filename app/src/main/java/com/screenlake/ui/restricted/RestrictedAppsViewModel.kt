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
    /** Installed apps, by name; a checked box means the app is recorded. */
    val apps: List<RestrictedApp> = emptyList()
)

sealed interface RestrictedAppsEffect {
    /** A toggle could not be saved; the switch is back to the saved value. */
    data object SaveFailed : RestrictedAppsEffect
}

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

    private val _effects = Channel<RestrictedAppsEffect>(Channel.BUFFERED)
    val effects: Flow<RestrictedAppsEffect> = _effects.receiveAsFlow()

    /** The saved rows, as last read. */
    private var saved: List<RestrictedApp>? = null

    /**
     * A choice not yet seen in the saved rows. [savedAfterReading] is set when its write returns:
     * the number of readings of the rows begun by then.
     */
    private data class PendingChoice(val restricted: Boolean, val requestId: Long, val savedAfterReading: Long? = null)

    /**
     * Choices not yet seen in the saved rows, by package. They are shown over the saved rows, so
     * an older reading of the rows cannot show an older choice. An entry goes when its save fails,
     * or, once its write has returned, when a reading begun after that shows its value: matching
     * the value alone could be a reading taken before the write. Used on the main thread only.
     */
    private val pending = mutableMapOf<String, PendingChoice>()
    private var nextRequestId = 0L

    /** Readings of the saved rows begun so far, and the one [saved] comes from. */
    private var readingsBegun = 0L
    private var savedReading = 0L

    /** Icons by package, loaded once: looking them up is slow. Guarded by itself. */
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
                val reading = ++readingsBegun
                saved = withContext(ioDispatcher) { rowsToShow(rows) }
                savedReading = reading
                dropConfirmedChoices()
                publish()
            }
        }
    }

    /**
     * Switches whether [app] is recorded. The screen changes at once; the saved row, and from it the
     * capture filter, follow in order (see [RestrictedAppRepository.saveUserRestriction]).
     */
    fun onAppToggled(app: RestrictedApp) {
        val packageName = app.packageName ?: return
        val current = _state.value.apps.firstOrNull { it.packageName == packageName } ?: return
        val toggled = current.copy(isUserRestricted = !current.isUserRestricted)
        val requestId = nextRequestId++
        pending[packageName] = PendingChoice(toggled.isUserRestricted, requestId)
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
            }
            // Only the latest choice for the app counts; an earlier one finishing must not uncover
            // an older value while a later one is still being saved.
            val latest = pending[packageName]?.takeIf { it.requestId == requestId }
            if (latest != null) {
                // A failed choice goes, so the saved value shows again. A saved one stays until a
                // reading of the rows shows it.
                if (savedOk) {
                    pending[packageName] = latest.copy(savedAfterReading = readingsBegun)
                } else {
                    pending.remove(packageName)
                }
            }
            dropConfirmedChoices()
            publish()
            if (!savedOk) _effects.send(RestrictedAppsEffect.SaveFailed)
        }
    }

    /** Drops saved choices shown by the rows as last read, when that reading began after the write. */
    private fun dropConfirmedChoices() {
        val rows = saved ?: return
        pending.entries.removeAll { (packageName, choice) ->
            val savedAfter = choice.savedAfterReading ?: return@removeAll false
            savedReading > savedAfter &&
                rows.any { it.packageName == packageName && it.isUserRestricted == choice.restricted }
        }
    }

    /** Shows the saved rows, with the choices not yet seen in them over them. */
    private fun publish() {
        val rows = saved ?: return
        _state.value = RestrictedAppsUiState(
            loading = false,
            apps = rows.map { app ->
                pending[app.packageName]?.let { app.copy(isUserRestricted = it.restricted) } ?: app
            }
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
            val icon = synchronized(icons) { icons.getOrPut(packageName) { appIcons.icon(packageName) } }
                ?: return@mapNotNull null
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
