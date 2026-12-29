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
import kotlinx.coroutines.withContext

@Singleton
class RestrictedAppRepository @Inject constructor(
    private val context: Context,
    private val restrictedAppDao: RestrictedAppDao,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {
    val allApps: Flow<List<RestrictedAppPersistentEntity>> = restrictedAppDao.getAllRestrictedAppsFlow()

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
     * key [com.screenlake.recorder.services.ScreenshotService.isRestrictedApp] matches user
     * restrictions on, and the same set the service and the record screen load.
     */
    suspend fun userRestrictedAppNames(): HashSet<String> = withContext(ioDispatcher) {
        restrictedAppDao.getUserRestrictedApps().map { it.appName }.toHashSet()
    }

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
