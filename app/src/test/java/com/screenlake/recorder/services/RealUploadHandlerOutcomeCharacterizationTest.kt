package com.screenlake.recorder.services

import android.app.Application
import android.content.Context
import androidx.lifecycle.LiveData
import androidx.test.core.app.ApplicationProvider
import com.amazonaws.AmazonServiceException
import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.repository.AwsService
import com.screenlake.data.repository.GeneralOperationsRepository
import com.screenlake.recorder.constants.ConstantSettings
import com.screenlake.recorder.upload.AwsConfigurationException
import com.screenlake.recorder.upload.AwsTransientException
import com.screenlake.recorder.upload.CredentialExpiredException
import com.screenlake.recorder.upload.Util
import com.screenlake.testutil.LiveDataTestSupport
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Call
import retrofit2.Response

/**
 * Characterization of RealUploadHandler outcomes: the HTTP status to UploadResult table, what is
 * deleted after success (and only then), and where each file is sent. Existing handler tests cover
 * the panelist guard and the credential-failure paths; this covers the rest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RealUploadHandlerOutcomeCharacterizationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val awsService = mockk<AwsService>()
    private val repository = mockk<GeneralOperationsRepository>(relaxed = true)
    private val util = mockk<Util>(relaxed = true)
    private val created = mutableListOf<File>()

    private var savedSuccessful: Boolean? = null
    private var savedTime: Long? = null

    @Before
    fun setUp() {
        // Run LiveData tasks immediately: the real main-thread handler is bound to the first
        // test's Robolectric looper, so a later test would never see a postValue.
        LiveDataTestSupport.runTasksImmediately()
        LiveDataTestSupport.clearPendingPost(
            ScreenshotService.lastUploadSuccessful,
            ScreenshotService.lastUploadTime,
            UploadWorker.uploadFeedback
        )
        savedSuccessful = ScreenshotService.lastUploadSuccessful.value
        savedTime = ScreenshotService.lastUploadTime.value
        // Observed values are set with setValue-style access below, so start from a known state.
        ScreenshotService.lastUploadSuccessful.value = null
        ScreenshotService.lastUploadTime.value = null
        coEvery { util.generates3ShareUrl(any(), any(), any()) } returns "https://s3.example.invalid/upload"
    }

    @After
    fun tearDown() {
        LiveDataTestSupport.restoreExecutor()
        ScreenshotService.lastUploadSuccessful.value = savedSuccessful
        ScreenshotService.lastUploadTime.value = savedTime
        created.forEach { it.delete() }
    }

    /** postValue runs immediately (see setUp), so the value is readable right after the upload. */
    private fun <T> read(liveData: LiveData<T>): T? = liveData.value

    private fun lastSuccessful() = read(ScreenshotService.lastUploadSuccessful)

    private fun lastTime() = read(ScreenshotService.lastUploadTime)

    private fun handler() = RealUploadHandler(context, awsService, repository, util)

    private fun file(name: String): File = File(context.cacheDir, name).apply {
        writeText("dummy")
        created += this
    }

    private fun user(uploadImages: Boolean = true) = UserEntity(
        email = "participant@example.com",
        emailHash = "hash1",
        tenantId = "tenant_9",
        tenantName = "Acme",
        panelId = "panel_3",
        panelName = "Acme Panel",
        uploadImages = uploadImages
    )

    private fun respond(vararg codes: Int) {
        val calls = codes.map { code ->
            mockk<Call<ResponseBody>> {
                every { execute() } returns if (code in 200..299) {
                    Response.success("".toResponseBody())
                } else {
                    Response.error(code, "".toResponseBody())
                }
            }
        }
        every { awsService.uploadAsset(any(), any()) } returnsMany calls
    }

    private fun respondWith(error: Throwable) {
        every { awsService.uploadAsset(any(), any()) } returns mockk { every { execute() } throws error }
    }

    // ---- HTTP status table ----

    @Test
    fun `http status maps to a result and failed uploads keep the file and the record`() = runTest {
        val table = mapOf(
            400 to UploadResult.CONFIGURATION_FAILURE,
            404 to UploadResult.CONFIGURATION_FAILURE,
            409 to UploadResult.CONFIGURATION_FAILURE,
            408 to UploadResult.TRANSIENT_FAILURE,
            429 to UploadResult.TRANSIENT_FAILURE,
            500 to UploadResult.TRANSIENT_FAILURE,
            503 to UploadResult.TRANSIENT_FAILURE,
            599 to UploadResult.TRANSIENT_FAILURE,
            // NOTE: 600 is outside 500..599, so it is treated as a setup problem, not retried.
            600 to UploadResult.CONFIGURATION_FAILURE
        )
        table.forEach { (code, expected) ->
            val f = file("status_$code.zip")
            respond(code)

            val result = handler().uploadFile(f, entryId = 5, user = user())

            assertEquals("HTTP $code", expected, result)
            assertTrue("file kept for HTTP $code", f.exists())
        }
        coVerify(exactly = 0) { repository.deleteZip(any()) }
        coVerify(exactly = 0) { repository.resetCredentialFailureCount() }
        coVerify(exactly = table.size) { repository.saveLog("UPLOAD_HTTP_FAIL", any()) }
    }

    @Test
    fun `a failed http upload logs the code and the destination path`() = runTest {
        val f = file("log_failure.zip")
        respond(503)

        handler().uploadFile(f, entryId = 5, user = user())

        coVerify {
            repository.saveLog(
                "UPLOAD_HTTP_FAIL",
                "Upload failed HTTP 503 (Response.error()) for path: " +
                    "academia/tenant/tenant_9_Acme/panel/panel_3/V_12/panelist/hash1/log_failure.zip"
            )
        }
    }

    @Test
    fun `a failed zip upload marks the last upload failed but a failed csv does not`() = runTest {
        respond(500)
        handler().uploadFile(file("a.csv"), entryId = null, user = user())
        assertNull(lastSuccessful())

        respond(500)
        handler().uploadFile(file("a.zip"), entryId = 1, user = user())
        assertEquals(false, lastSuccessful())
    }

    // ---- success ----

    @Test
    fun `success deletes the file and its record, resets the failure count and logs`() = runTest {
        val f = file("ok.zip")
        respond(200)

        val result = handler().uploadFile(f, entryId = 42, user = user())

        assertEquals(UploadResult.SUCCESS, result)
        assertFalse(f.exists())
        coVerify(exactly = 1) { repository.deleteZip(42) }
        verify(exactly = 1) { repository.resetCredentialFailureCount() }
        coVerify { repository.saveLog("LAST_UPLOAD", any()) }
        assertEquals(true, lastSuccessful())
    }

    @Test
    fun `success without a record id deletes only the file`() = runTest {
        val f = file("log_data_1.csv")
        respond(200)

        assertEquals(UploadResult.SUCCESS, handler().uploadFile(f, entryId = null, user = user()))

        assertFalse(f.exists())
        coVerify(exactly = 0) { repository.deleteZip(any()) }
    }

    @Test
    fun `a successful csv upload leaves the last upload status alone`() = runTest {
        ScreenshotService.lastUploadSuccessful.value = false
        respond(200)

        handler().uploadFile(file("log_data_2.csv"), entryId = null, user = user())

        assertEquals(false, lastSuccessful())
    }

    @Test
    fun `a test upload reports its path through upload feedback`() = runTest {
        UploadWorker.uploadFeedback.value = ""
        respond(200)

        handler().uploadFile(file("t.zip"), entryId = null, user = user(), test = true)

        assertEquals(
            "Upload succeeded -> test/academia/tenant/tenant_9_Acme/panel/panel_3/V_12/panelist/hash1/t.zip",
            read(UploadWorker.uploadFeedback)
        )
    }

    // ---- exceptions thrown while uploading ----

    @Test
    fun `a network error is a transient failure and keeps the file`() = runTest {
        val f = file("net.zip")
        respondWith(IOException("connection reset"))

        assertEquals(UploadResult.TRANSIENT_FAILURE, handler().uploadFile(f, entryId = 1, user = user()))

        assertTrue(f.exists())
        coVerify { repository.saveLog(ConstantSettings.UPLOAD_FAILED, match { it.contains("connection reset") }) }
        assertEquals(false, lastSuccessful())
    }

    @Test
    fun `a socket timeout is a transient failure`() = runTest {
        respondWith(SocketTimeoutException("timeout"))

        assertEquals(UploadResult.TRANSIENT_FAILURE, handler().uploadFile(file("to.zip"), 1, user()))
    }

    @Test
    fun `an AWS service error with an auth code is an authentication failure`() = runTest {
        val error = AmazonServiceException("denied").apply {
            errorCode = "ExpiredToken"
            statusCode = 400
            errorType = AmazonServiceException.ErrorType.Client
        }
        respondWith(error)

        assertEquals(UploadResult.AUTHENTICATION_FAILURE, handler().uploadFile(file("auth.zip"), 1, user()))
        coVerify { repository.saveLog("UPLOAD_AUTH_FAILURE_CONFIRMED", "AmazonServiceException") }
    }

    @Test
    fun `an AWS service-side error is a transient failure`() = runTest {
        val error = AmazonServiceException("down").apply {
            errorCode = "InternalError"
            statusCode = 500
            errorType = AmazonServiceException.ErrorType.Service
        }
        respondWith(error)

        assertEquals(UploadResult.TRANSIENT_FAILURE, handler().uploadFile(file("svc.zip"), 1, user()))
    }

    @Test
    fun `an unrecognized exception is a configuration failure so it is not retried`() = runTest {
        val f = file("odd.zip")
        respondWith(IllegalArgumentException("bad url"))

        assertEquals(UploadResult.CONFIGURATION_FAILURE, handler().uploadFile(f, 1, user()))

        assertTrue(f.exists())
    }

    @Test
    fun `an AWS configuration error while signing the url is a configuration failure`() = runTest {
        val f = file("cfg.zip")
        coEvery { util.generates3ShareUrl(any(), any(), any()) } throws AwsConfigurationException("no bucket")

        assertEquals(UploadResult.CONFIGURATION_FAILURE, handler().uploadFile(f, 1, user()))

        assertTrue(f.exists())
        coVerify { repository.saveLog("UPLOAD_AWS_CONFIGURATION_FAILURE", "cfg.zip: no bucket") }
        assertEquals(false, lastSuccessful())
    }

    @Test
    fun `a transient error while signing the url logs the file and keeps it`() = runTest {
        val f = file("sign.zip")
        coEvery { util.generates3ShareUrl(any(), any(), any()) } throws AwsTransientException("slow")

        assertEquals(UploadResult.TRANSIENT_FAILURE, handler().uploadFile(f, 1, user()))

        assertTrue(f.exists())
        coVerify { repository.saveLog("UPLOAD_AWS_TRANSIENT_FAILURE", "sign.zip: slow") }
    }

    // ---- retry after a rejected upload ----

    @Test
    fun `a rejection followed by a server error after refreshing is transient`() = runTest {
        val f = file("mix.zip")
        respond(403, 503)

        assertEquals(UploadResult.TRANSIENT_FAILURE, handler().uploadFile(f, 1, user()))

        coVerify(exactly = 1) { util.refreshUploadSession(any()) }
        assertTrue(f.exists())
    }

    @Test
    fun `a rejection when the refresh itself fails is an authentication failure and keeps the file`() = runTest {
        val f = file("refresh.zip")
        respond(401)
        coEvery { util.refreshUploadSession(any()) } throws CredentialExpiredException("no session")

        assertEquals(UploadResult.AUTHENTICATION_FAILURE, handler().uploadFile(f, 1, user()))

        assertTrue(f.exists())
        verify(exactly = 1) { awsService.uploadAsset(any(), any()) }
    }

    @Test
    fun `a rejection is retried once, a second rejection logs both attempts`() = runTest {
        respond(401, 403)

        handler().uploadFile(file("twice.zip"), 1, user())

        coVerify(exactly = 1) { repository.saveLog("UPLOAD_AUTH_FAILURE_CONFIRMED", "http_401") }
        coVerify(exactly = 1) { repository.saveLog("UPLOAD_AUTH_FAILURE_CONFIRMED", "http_403") }
    }

    @Test
    fun `other statuses are not retried with a fresh session`() = runTest {
        respond(500)

        handler().uploadFile(file("once.zip"), 1, user())

        coVerify(exactly = 0) { util.refreshUploadSession(any()) }
        verify(exactly = 1) { awsService.uploadAsset(any(), any()) }
    }

    // ---- prepareUploadSession ----

    @Test
    fun `prepareUploadSession maps each credential outcome`() = runTest {
        coEvery { util.prepareUploadSession(any()) } returns Unit
        assertEquals(UploadResult.SUCCESS, handler().prepareUploadSession())

        coEvery { util.prepareUploadSession(any()) } throws CredentialExpiredException("gone")
        assertEquals(UploadResult.AUTHENTICATION_FAILURE, handler().prepareUploadSession())
        coVerify {
            repository.saveLog(
                ConstantSettings.UPLOAD_CREDENTIAL_FAILURE,
                "Credential refresh and silent reauth both failed -> gone"
            )
        }

        coEvery { util.prepareUploadSession(any()) } throws AwsTransientException("offline")
        assertEquals(UploadResult.TRANSIENT_FAILURE, handler().prepareUploadSession())
        coVerify { repository.saveLog("UPLOAD_AWS_TRANSIENT_FAILURE", "offline") }

        coEvery { util.prepareUploadSession(any()) } throws AwsConfigurationException("no pool")
        assertEquals(UploadResult.CONFIGURATION_FAILURE, handler().prepareUploadSession())
        coVerify { repository.saveLog("UPLOAD_AWS_CONFIGURATION_FAILURE", "no pool") }
    }

    // ---- destination paths ----

    private suspend fun pathFor(file: File, user: UserEntity, test: Boolean = false): String {
        val path = slot<String>()
        coEvery { util.generates3ShareUrl(any(), any(), capture(path)) } returns "https://s3.example.invalid/upload"
        respond(200)
        handler().uploadFile(file, entryId = null, user = user, test = test)
        return path.captured
    }

    @Test
    fun `zip path for a participant who uploads images`() = runTest {
        assertEquals(
            "academia/tenant/tenant_9_Acme/panel/panel_3/V_12/panelist/hash1/p1.zip",
            pathFor(file("p1.zip"), user())
        )
    }

    @Test
    fun `zip path for a participant who does not upload images has no academia or panel segment`() = runTest {
        assertEquals(
            "tenant/tenant_9_Acme/V_12/hash1/p2.zip",
            pathFor(file("p2.zip"), user(uploadImages = false))
        )
    }

    @Test
    fun `csv paths use a random name under log_events_v2`() = runTest {
        val withImages = pathFor(file("log_data_a.csv"), user())
        val without = pathFor(file("log_data_b.csv"), user(uploadImages = false))

        val uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        assertTrue(withImages, Regex("academia/log_events_v2/hash1/V_12/$uuid\\.csv").matches(withImages))
        assertTrue(without, Regex("log_events_v2/hash1/V_12/$uuid\\.csv").matches(without))
    }

    @Test
    fun `a test upload is prefixed with test`() = runTest {
        assertEquals(
            "test/academia/tenant/tenant_9_Acme/panel/panel_3/V_12/panelist/hash1/p3.zip",
            pathFor(file("p3.zip"), user(), test = true)
        )
    }

    @Test
    fun `the build version in the path is fixed at V_12`() = runTest {
        // NOTE: getBuildVersion() returns the literal "V_12"; the BuildConfig version is commented
        // out, so the path does not change with the app's versionCode.
        assertTrue(pathFor(file("p4.zip"), user()).contains("/V_12/"))
    }

    @Test
    fun `a zip upload stamps the last upload time, a csv upload does not`() = runTest {
        pathFor(file("log_data_c.csv"), user())
        assertNull(lastTime())

        pathFor(file("p5.zip"), user())
        assertTrue(lastTime()!! > 0L)
    }
}
