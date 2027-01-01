package com.screenlake.recorder.services

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.screenlake.BuildConfig
import com.screenlake.data.database.entity.AccessibilityEventEntity
import com.screenlake.data.database.entity.AppSegmentEntity
import com.screenlake.data.database.entity.LogEventEntity
import com.screenlake.data.database.entity.ScreenshotEntity
import com.screenlake.data.database.entity.ScreenshotZipEntity
import com.screenlake.data.database.entity.SessionEntity
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.AccessibilityEventRepository
import com.screenlake.data.repository.CaptureStateRepository
import com.screenlake.data.repository.LogRepository
import com.screenlake.data.repository.PackageEventRepository
import com.screenlake.data.repository.ParticipantDataGate
import com.screenlake.data.repository.ScreenshotRepository
import com.screenlake.data.repository.ScreenshotZipRepository
import com.screenlake.data.repository.SessionRepository
import com.screenlake.data.repository.UserRepository
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.screenshot.DataTransformation
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Characterization of what ZipFileWorker writes, end to end through doWork(): the file names,
 * which files go into which zip, the manifest, and the zip rows queued for upload. The CSV columns
 * themselves are pinned by DataTransformationCsvCharacterizationTest. These pin current behavior,
 * quirks included, as the safety net for splitting the worker (AC-1557 step 6.2). A change here
 * changes what reaches the research bucket.
 *
 * Not covered: the package event zip, which runs only with ResearchConfig.LOG_PACKAGE_EVENTS
 * (false in this build, and a compile-time constant).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ZipFileWorkerOutputCharacterizationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val filesDir: File = context.filesDir
    private val userRepository: UserRepository = mockk(relaxed = true)
    private val zipRepository: ScreenshotZipRepository = mockk(relaxed = true)
    private val screenshotRepository: ScreenshotRepository = mockk(relaxed = true)
    private val logRepository: LogRepository = mockk(relaxed = true)
    private val accessibilityRepository: AccessibilityEventRepository = mockk(relaxed = true)
    private val sessionRepository: SessionRepository = mockk(relaxed = true)
    private val zipRows = mutableListOf<ScreenshotZipEntity>()

    private val user = UserEntity(
        email = "participant@example.org",
        panelId = "panel-7",
        panelName = "Panel Seven",
        uploadImages = true
    )

    private val uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"

    @Before
    fun setUp() {
        filesDir.listFiles()?.forEach { it.deleteRecursively() }
        coEvery { userRepository.getUser() } returns user
        coEvery { logRepository.logCount() } returns 0
        every { zipRepository.insertScreenshotZip(any()) } answers { zipRows += firstArg<ScreenshotZipEntity>() }
    }

    @After
    fun tearDown() {
        filesDir.listFiles()?.forEach { it.deleteRecursively() }
        if (ZipFileWorker.mutex.isLocked) ZipFileWorker.mutex.unlock()
    }

    @Test
    fun `one batch makes a CSV zip and an image zip, sharing one id and one manifest`() = runBlocking {
        val shots = listOf(screenshot(1, image = true), screenshot(2, image = true))
        batches(shots)
        coEvery { accessibilityRepository.getPending() } returns listOf(
            AccessibilityEventEntity(
                eventType = "SCREEN_TEXT",
                eventTime = 1_000L,
                sessionId = "s1",
                packageName = "com.chat"
            ).also { it.id = 31 }
        )
        coEvery { sessionRepository.getSessionsById(listOf("s1")) } returns listOf(
            SessionEntity(sessionId = "s1", sessionStartEpoch = 500L).also { it.id = 11 }
        )
        coEvery { sessionRepository.getAppSegmentsBySessionId(listOf("s1")) } returns listOf(
            AppSegmentEntity(appTitle = "com.chat", sessionId = "s1", appSegmentId = "seg1").also { it.id = 21 }
        )

        assertEquals(ListenableWorker.Result.success(), worker().doWork())

        // Only the two zips are left: the CSVs, the manifest and the zipped images are deleted.
        val left = outputs().map { it.name }.sorted()
        assertEquals(2, left.size)
        // Both source images are deleted once zipped (they live in a subfolder outputs() skips).
        assertFalse(File(filesDir, "shots/shot_1.jpg").exists())
        assertFalse(File(filesDir, "shots/shot_2.jpg").exists())
        val csvZip = left.single { it.startsWith("csv_zip_") }
        val imageZip = left.single { it.startsWith("image_zip_") }
        val id = Regex("csv_zip_($uuid)\\.zip").matchEntire(csvZip)!!.groupValues[1]
        assertEquals("image_zip_${id}_2.zip", imageZip)

        // CSV zip: the data files in this order, then the manifest, flat (no folders).
        assertEquals(
            listOf(
                "app_accessibility_data_csv_$id.csv",
                "screenshot_data_csv_$id.csv",
                "session_data_csv_$id.csv",
                "app_segment_data_csv_$id.csv",
                "manifest_$id.csv"
            ),
            entries(File(filesDir, csvZip))
        )
        // Image zip: the images by file name, then the same manifest.
        assertEquals(listOf("shot_1.jpg", "shot_2.jpg", "manifest_$id.csv"), entries(File(filesDir, imageZip)))
        assertEquals(
            read(File(filesDir, csvZip), "manifest_$id.csv"),
            read(File(filesDir, imageZip), "manifest_$id.csv")
        )
        assertEquals("image-1", read(File(filesDir, imageZip), "shot_1.jpg"))

        // The screenshot CSV is what DataTransformation writes, with each row's zip_file_id set
        // to the image zip's name.
        shots.forEach { assertEquals(imageZip, it.zipFileId) }
        assertEquals(
            DataTransformation.createScreenshotCsv(shots),
            read(File(filesDir, csvZip), "screenshot_data_csv_$id.csv")
        )

        // Two zip rows, CSV first, for the signed-in participant.
        assertEquals(
            listOf(File(filesDir, csvZip).toString(), File(filesDir, imageZip).toString()),
            zipRows.map {
                it.file
            }
        )
        zipRows.forEach {
            assertEquals("participant@example.org", it.user)
            assertEquals("panel-7", it.panelId)
            assertEquals("Panel Seven", it.panelName)
            assertEquals(false, it.toDelete)
        }

        // The zipped rows are deleted.
        verify { screenshotRepository.deleteScreenshots(listOf(1, 2)) }
        coVerify { accessibilityRepository.delete(listOf(31)) }
        verify { sessionRepository.deleteSessionsId(listOf(11)) }
        verify { sessionRepository.deleteAppSegments(listOf("21")) }
    }

    @Test
    fun `the manifest has one header and one row`() = runBlocking {
        batches(listOf(screenshot(1)))

        worker().doWork()

        val csvZip = outputs().single { it.name.startsWith("csv_zip_") }
        val id = csvZip.name.removePrefix("csv_zip_").removeSuffix(".zip")
        val lines = read(csvZip, "manifest_$id.csv").split("\n")
        assertEquals(
            "\"app_version\",\"schema_version\",\"zip_id\",\"recorded_at_epoch_ms\",\"recorded_at_utc\"",
            lines[0]
        )
        // Exactly five quoted, comma-separated fields. Despite its name, the last is the date
        // only, as MM/dd/yyyy.
        val row = Regex("\"([^\",]*)\",\"([^\",]*)\",\"([^\",]*)\",\"(\\d{13})\",\"(\\d{2}/\\d{2}/\\d{4})\"")
            .matchEntire(lines[1])
        assertNotNull(lines[1], row)
        assertEquals(
            listOf(BuildConfig.VERSION_NAME, ConstantSettings.DATA_SCHEMA_VERSION.toString(), id),
            row!!.groupValues.subList(1, 4)
        )
        // Ends with a newline, and nothing after it.
        assertEquals(listOf(""), lines.drop(2))
    }

    @Test
    fun `images of restricted apps, missing files and no-image studies stay out of the image zip`() = runBlocking {
        val restricted = screenshot(1, image = true, restricted = true)
        val missing = screenshot(2).apply {
            // Named, with a path, but no file there.
            fileName = "shot_2.jpg"
            filePath = File(filesDir, "shots/shot_2.jpg").path
        }
        val kept = screenshot(3, image = true)
        batches(listOf(restricted, missing, kept))

        worker().doWork()

        val imageZip = outputs().single { it.name.startsWith("image_zip_") }
        assertEquals(listOf("shot_3.jpg"), entries(imageZip).filterNot { it.startsWith("manifest_") })
        // The image zip is named for the batch size, not for the images in it.
        assertTrue(imageZip.name, imageZip.name.endsWith("_3.zip"))
        // The restricted app's image is left on disk: only zipped images are deleted.
        assertTrue(File(filesDir, "shots/shot_1.jpg").exists())
        assertFalse(File(filesDir, "shots/shot_3.jpg").exists())
    }

    @Test
    fun `a named screenshot with no path ends the run before any zip, after some data is deleted`() = runBlocking {
        // Current behavior, pinned as a known defect for step 6.4: processScreenshots reads
        // filePath!! for every captured screenshot with a file name.
        val broken = screenshot(1).apply { fileName = "shot_1.jpg" }
        batches(listOf(broken))
        coEvery { accessibilityRepository.getPending() } returns listOf(
            AccessibilityEventEntity(eventType = "SCREEN_TEXT", eventTime = 1_000L, sessionId = "s1").also { it.id = 5 }
        )

        // The worker reports success, so the failure only shows in the event log.
        assertEquals(ListenableWorker.Result.success(), worker().doWork())

        assertTrue(zipRows.isEmpty())
        verify(exactly = 0) { screenshotRepository.deleteScreenshots(any()) }
        // The accessibility events were already written to a CSV and deleted from the database,
        // but that CSV is never zipped: it stays in the folder, where the upload does not look.
        coVerify { accessibilityRepository.delete(listOf(5)) }
        val left = outputs().map { it.name }
        assertTrue(left.toString(), left.any { it.startsWith("app_accessibility_data_csv_") })
        assertTrue(left.toString(), left.any { it.startsWith("screenshot_data_csv_") })
        assertTrue(left.toString(), left.none { it.endsWith(".zip") })
    }

    @Test
    fun `with images off there is no image zip, but rows still point at one`() = runBlocking {
        user.uploadImages = false
        val shots = listOf(screenshot(1, image = true))
        batches(shots)

        worker().doWork()

        val names = outputs().map { it.name }
        assertEquals(1, names.size)
        assertTrue(names.single().startsWith("csv_zip_"))
        val id = names.single().removePrefix("csv_zip_").removeSuffix(".zip")
        assertEquals("image_zip_${id}_1.zip", shots.single().zipFileId)
        assertEquals(1, zipRows.size)
    }

    @Test
    fun `batches of 50 each get their own id, paged by the last id`() = runBlocking {
        val first = (1..50).map { screenshot(it) }
        val second = (51..53).map { screenshot(it) }
        coEvery { screenshotRepository.getScreenshotCount() } returns 53
        every { screenshotRepository.getPaginateScreenshotsById(0L, null, 50) } returns first
        every { screenshotRepository.getPaginateScreenshotsById(0L, 50, 50) } returns second

        worker().doWork()

        val csvZips = outputs().map { it.name }.filter { it.startsWith("csv_zip_") }
        assertEquals(2, csvZips.size)
        assertEquals(2, zipRows.size)
        first.forEach { assertTrue(it.zipFileId!!.endsWith("_50.zip")) }
        second.forEach { assertTrue(it.zipFileId!!.endsWith("_3.zip")) }
        // A short page ends the run: no third query.
        verify(exactly = 2) { screenshotRepository.getPaginateScreenshotsById(any(), any(), any()) }
    }

    @Test
    fun `logs go to their own CSV, left beside the zips rather than zipped`() = runBlocking {
        coEvery { logRepository.logCount() } returns 2
        val logs = listOf(
            LogEventEntity(event = "A", msg = "first", user = "u", timestamp = "t1").also { it.id = 1 },
            LogEventEntity(event = "B", msg = "second", user = "u", timestamp = "t2").also { it.id = 2 }
        )
        coEvery { logRepository.getLogs(1000, 0) } returns logs
        coEvery { screenshotRepository.getScreenshotCount() } returns 0

        worker().doWork()

        val names = outputs().map { it.name }
        val logCsv = names.single()
        assertTrue(logCsv, logCsv.matches(Regex("log_data_$uuid\\.csv")))
        assertEquals(DataTransformation.getAndSaveLogs(logs), File(filesDir, logCsv).readText())
        // No zip and no zip row: the upload picks the log CSV up from the folder.
        assertTrue(zipRows.isEmpty())
        coVerify { logRepository.deleteLogEvents(listOf(1, 2)) }
    }

    @Test
    fun `a single log row is not exported`() = runBlocking {
        coEvery { logRepository.logCount() } returns 1
        coEvery { screenshotRepository.getScreenshotCount() } returns 0

        worker().doWork()

        assertTrue(outputs().isEmpty())
        coVerify(exactly = 0) { logRepository.getLogs(any(), any()) }
    }

    /** The files the run left in the app's folder (the test images live in a subfolder). */
    private fun outputs(): List<File> = filesDir.listFiles()!!.filter { it.isFile }

    private fun batches(shots: List<ScreenshotEntity>) {
        coEvery { screenshotRepository.getScreenshotCount() } returns shots.size
        every { screenshotRepository.getPaginateScreenshotsById(0L, null, 50) } returns shots
    }

    private fun screenshot(id: Int, image: Boolean = false, restricted: Boolean = false): ScreenshotEntity {
        val shot = ScreenshotEntity(
            user = "hash",
            epochTimeStamp = 1_000L + id,
            sessionId = "s1",
            currentAppInUse = "com.chat",
            isAppRestricted = restricted,
            isOcrComplete = true,
            text = "text $id"
        ).also { it.id = id }
        if (image) {
            val file = File(filesDir, "shots/shot_$id.jpg").apply {
                parentFile!!.mkdirs()
                writeText("image-$id")
            }
            shot.filePath = file.path
            shot.fileName = file.name
        }
        return shot
    }

    private fun entries(zip: File): List<String> = ZipFile(zip).use { z -> z.entries().toList().map { it.name } }

    private fun read(zip: File, entry: String): String =
        ZipFile(zip).use { z -> z.getInputStream(z.getEntry(entry)).bufferedReader().readText() }

    private fun worker(): ZipFileWorker = TestListenableWorkerBuilder<ZipFileWorker>(context)
        .setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters
            ): ListenableWorker = ZipFileWorker(
                appContext,
                workerParameters,
                userRepository,
                zipRepository,
                screenshotRepository,
                logRepository,
                accessibilityRepository,
                mockk<PackageEventRepository>(relaxed = true),
                sessionRepository,
                CaptureStateRepository(),
                ParticipantDataGate()
            )
        })
        .build()
}
