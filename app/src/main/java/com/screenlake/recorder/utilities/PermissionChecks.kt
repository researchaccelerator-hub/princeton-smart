package com.screenlake.recorder.utilities

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AppOpsManager
import android.content.Context
import android.os.PowerManager
import android.view.accessibility.AccessibilityManager
import com.screenlake.recorder.services.TouchAccessibilityService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** The special access the app needs, each granted by the participant in system settings. */
interface PermissionChecks {
    /** Usage access: which app is in the foreground, so sensitive apps are not recorded. */
    fun hasUsageAccess(): Boolean

    /** The app is exempt from battery optimization, so recording is not stopped in the background. */
    fun isIgnoringBatteryOptimizations(): Boolean

    /** The app's accessibility service is turned on. */
    fun isAccessibilityServiceEnabled(): Boolean
}

@Singleton
class AndroidPermissionChecks @Inject constructor(@ApplicationContext private val context: Context) :
    PermissionChecks {

    override fun hasUsageAccess(): Boolean = try {
        val applicationInfo = context.packageManager.getApplicationInfo(context.packageName, 0)
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            applicationInfo.uid,
            applicationInfo.packageName
        ) == AppOpsManager.MODE_ALLOWED
    } catch (e: Exception) {
        false
    }

    override fun isIgnoringBatteryOptimizations(): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    override fun isAccessibilityServiceEnabled(): Boolean {
        val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
            val service = it.resolveInfo.serviceInfo
            service.packageName == context.packageName && service.name == TouchAccessibilityService::class.java.name
        }
    }
}
