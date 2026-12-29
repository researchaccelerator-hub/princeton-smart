package com.screenlake.recorder.viewmodels

import androidx.lifecycle.*
import com.screenlake.data.database.entity.RestrictedAppPersistentEntity
import com.screenlake.data.model.RestrictedApp
import com.screenlake.data.repository.RestrictedAppRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch

@HiltViewModel
class RestrictedAppViewModel @Inject constructor(private val restrictedAppRepository: RestrictedAppRepository) :
    ViewModel() {

    init {
        viewModelScope.launch {
            restrictedAppRepository.insertRestrictedApps()
        }
    }

    val restrictedApps: LiveData<List<RestrictedAppPersistentEntity>> = restrictedAppRepository.allApps.asLiveData()

    /** Saves the participant's choice and returns the user-restricted app names after it. */
    suspend fun updateAppIsUserRestricted(restrictedApp: RestrictedApp): HashSet<String> {
        restrictedAppRepository.updateAppIsUserRestricted(restrictedApp)
        return restrictedAppRepository.userRestrictedAppNames()
    }
}
