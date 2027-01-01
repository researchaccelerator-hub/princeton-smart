package com.screenlake.recorder.utilities

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Installed apps' icons. */
interface AppIcons {
    /** The app's icon, or null when it is not installed. */
    fun icon(packageName: String): Drawable?
}

@Singleton
class PackageManagerAppIcons @Inject constructor(@ApplicationContext private val context: Context) : AppIcons {
    override fun icon(packageName: String): Drawable? = try {
        context.packageManager.getApplicationIcon(packageName)
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }
}
