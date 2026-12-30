package com.screenlake.data.repository

import android.content.Context
import com.screenlake.data.database.dao.RestrictedAppDao
import com.screenlake.data.database.entity.RestrictedAppPersistentEntity
import com.screenlake.data.model.RestrictedApp
import com.screenlake.di.IoDispatcher
import com.screenlake.recorder.ocr.Assets
import com.screenlake.recorder.utilities.BaseUtility
import com.screenlake.recorder.utilities.BaseUtility.toRestrictedApp
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
class RestrictedAppRepository @Inject constructor(
    private val context: Context,
    private val restrictedAppDao: RestrictedAppDao,
    private val captureState: CaptureStateRepository,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {
    val allApps: Flow<List<RestrictedAppPersistentEntity>> = restrictedAppDao.getAllRestrictedAppsFlow()

    /** Serializes [saveUserRestriction] so toggles reach the capture filter in the order they were saved. */
    private val userRestrictionLock = Mutex()

    /**
     * Saves one app's user restriction, then sets the capture filter's user-restricted names to the
     * saved ones, all under one lock. Without it, two quick toggles could each read the table and
     * the earlier, staler read could be set last, dropping the later restriction.
     */
    suspend fun saveUserRestriction(restrictedApp: RestrictedApp) = userRestrictionLock.withLock {
        updateAppIsUserRestricted(restrictedApp)
        captureState.setUserRestrictedAppNames(userRestrictedAppNames())
    }

    suspend fun updateAppIsUserRestricted(restrictedAPP: RestrictedApp) {
        restrictedAPP.id?.let {
            restrictedAppDao.updateRestrictedApp(
                it,
                restrictedAPP.isUserRestricted
            )
        }
    }

    /**
     * Display names of the apps the participant switched off, read from the saved rows. This is the
     * key [CaptureStateRepository.isRestrictedApp] matches user
     * restrictions on, and the same set the service and the record screen load.
     */
    suspend fun userRestrictedAppNames(): HashSet<String> = withContext(ioDispatcher) {
        restrictedAppDao.getUserRestrictedApps().map { it.appName }.toHashSet()
    }

    fun getAllApps(): List<RestrictedAppPersistentEntity> = restrictedAppDao.getAllRestrictedApps()

    suspend fun insertRestrictedApps() {
        val appsInstalled = BaseUtility.getInstalledApps(context)
        val pm = context.packageManager
        val packages = appsInstalled.map { packageInfo ->
            val currAppName = pm.getApplicationLabel(packageInfo).toString()
            packageInfo.toRestrictedApp(currAppName)
        }
        packages.forEach {
            restrictedAppDao.insertRestrictedApp(it)
        }
    }
}
