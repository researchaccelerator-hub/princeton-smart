package com.screenlake.recorder.upload

import android.content.Context
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import io.mockk.mockk
import java.net.URI
import java.net.URLDecoder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The presigned PUT URL the uploader sends files to. RealUploadHandler uploads with its own
 * HTTP client and headers, so the URL must sign only the host: a signed content type or
 * checksum header would make S3 reject every upload with 403.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class S3UploadGatewayPresignTest {

    private val context = mockk<Context>(relaxed = true)

    private suspend fun presignedUrl(key: String): URI {
        val gateway = S3UploadGateway(mockk()).apply {
            isOnline = { true }
            loadCredentials = { Credentials("AKIDEXAMPLE", "secret", "session-token") }
        }
        return URI(gateway.presignedUploadUrl(context, "/data/files/$key", key))
    }

    private fun URI.params(): Map<String, String> = rawQuery.split("&").associate {
        val (name, value) = it.split("=", limit = 2)
        URLDecoder.decode(name, "UTF-8") to URLDecoder.decode(value, "UTF-8")
    }

    @Test
    fun `the URL is a SigV4 query signature over the host header only`() = runTest {
        val url = presignedUrl("panel/user/file.zip")
        val params = url.params()

        assertEquals("https", url.scheme)
        assertTrue(url.rawPath, url.rawPath.endsWith("/panel/user/file.zip"))
        assertEquals("AWS4-HMAC-SHA256", params["X-Amz-Algorithm"])
        assertEquals("host", params["X-Amz-SignedHeaders"])
        assertTrue(params["X-Amz-Credential"].orEmpty().startsWith("AKIDEXAMPLE/"))
        assertEquals("session-token", params["X-Amz-Security-Token"])
        assertTrue(params["X-Amz-Signature"].orEmpty().isNotEmpty())
    }

    @Test
    fun `the URL is valid for one hour`() = runTest {
        assertEquals("3600", presignedUrl("a.zip").params()["X-Amz-Expires"])
    }

    @Test
    fun `the URL asks for no checksum, so the uploader does not have to send one`() = runTest {
        val names = presignedUrl("a.zip").params().keys.map { it.lowercase() }

        assertFalse(names.toString(), names.any { "checksum" in it })
    }
}
