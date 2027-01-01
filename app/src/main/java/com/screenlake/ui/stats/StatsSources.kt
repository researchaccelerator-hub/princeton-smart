package com.screenlake.ui.stats

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.screenlake.recorder.services.UploadWorker
import com.screenlake.recorder.services.ZipFileWorker
import com.screenlake.recorder.utilities.BaseUtility
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext

/** Image and zip files in the app's internal storage. */
data class FileCounts(val images: Int, val zips: Int)

/** The stats screen's device-side sources, behind interfaces so its ViewModel can be tested. */
interface StatsSources {
    /** Whether a zip is queued or running, or an upload is running (a run waiting for a network is not). */
    val uploadWorkBusy: Flow<Boolean>

    /** Counts the image and zip files in internal storage, in all subdirectories. */
    suspend fun countFiles(): FileCounts

    /** The app's label, or the package name when it has none. */
    fun appLabel(packageName: String): String
}

@Singleton
class AndroidStatsSources @Inject constructor(@ApplicationContext private val context: Context) : StatsSources {

    // WorkManager tags every request with its worker class, so these cover the hourly jobs as
    // well as the on-demand ones.
    override val uploadWorkBusy: Flow<Boolean>
        get() {
            val workManager = WorkManager.getInstance(context)
            return combine(
                workManager.getWorkInfosForUniqueWorkFlow(ZipFileWorker.ZIP_ON_DEMAND_WORK),
                workManager.getWorkInfosByTagFlow(ZipFileWorker::class.java.name),
                workManager.getWorkInfosByTagFlow(UploadWorker::class.java.name)
            ) { zipOnDemand, zips, uploads ->
                zipOnDemand.any { !it.state.isFinished } ||
                    zips.any { it.state == WorkInfo.State.RUNNING } ||
                    uploads.any { it.state == WorkInfo.State.RUNNING }
            }
        }

    /** Checks for cancellation at every file, so a refresh or leaving the screen stops a scan. */
    override suspend fun countFiles(): FileCounts = withContext(Dispatchers.IO) {
        var images = 0
        var zips = 0
        for (file in context.filesDir.walkTopDown()) {
            ensureActive()
            if (!file.isFile) continue
            val name = file.name.lowercase()
            when {
                IMAGE_EXTENSIONS.any { name.endsWith(it) } -> images++
                name.endsWith(".zip") -> zips++
            }
        }
        FileCounts(images, zips)
    }

    override fun appLabel(packageName: String): String = BaseUtility.getAppNameFromPackage(context, packageName)

    private companion object {
        val IMAGE_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".gif")
    }
}
