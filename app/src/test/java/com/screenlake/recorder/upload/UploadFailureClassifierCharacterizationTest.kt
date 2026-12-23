package com.screenlake.recorder.upload

import com.amazonaws.AmazonClientException
import com.amazonaws.AmazonServiceException
import com.amazonaws.AmazonServiceException.ErrorType
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tables behind UploadFailureClassifier, which RealUploadHandler turns into retry (network,
 * server), sign-in (authentication) or give-up-for-now (anything else). UploadFailureClassifierTest
 * has one example per category; this pins which codes and statuses belong to each.
 */
class UploadFailureClassifierCharacterizationTest {

    private fun service(code: String?, status: Int, type: ErrorType) = AmazonServiceException("x").apply {
        errorCode = code
        statusCode = status
        errorType = type
    }

    private data class Verdict(val auth: Boolean, val server: Boolean, val network: Boolean)

    private fun verdict(error: Throwable) = Verdict(
        UploadFailureClassifier.isAuthenticationFailure(error),
        UploadFailureClassifier.isServerFailure(error),
        UploadFailureClassifier.isNetworkFailure(error)
    )

    @Test
    fun `every authentication error code is an authentication failure`() {
        listOf(
            "NotAuthorizedException",
            "ExpiredToken",
            "ExpiredTokenException",
            "InvalidClientTokenId",
            "InvalidAccessKeyId",
            "SignatureDoesNotMatch",
            "AccessDenied",
            "TokenRefreshRequired"
        ).forEach { code ->
            assertEquals(
                code,
                Verdict(auth = true, server = false, network = false),
                verdict(service(code, 400, ErrorType.Client))
            )
        }
    }

    @Test
    fun `status 401 and 403 are authentication failures whatever the code`() {
        assertTrue(UploadFailureClassifier.isAuthenticationFailure(service("Whatever", 401, ErrorType.Client)))
        assertTrue(UploadFailureClassifier.isAuthenticationFailure(service(null, 403, ErrorType.Client)))
        assertFalse(UploadFailureClassifier.isAuthenticationFailure(service("Whatever", 400, ErrorType.Client)))
        assertFalse(UploadFailureClassifier.isAuthenticationFailure(service("Whatever", 404, ErrorType.Client)))
    }

    @Test
    fun `every throttling error code is a server failure`() {
        listOf(
            "TooManyRequestsException",
            "ThrottlingException",
            "Throttling",
            "RequestLimitExceeded",
            "SlowDown",
            "LimitExceededException"
        ).forEach { code ->
            assertEquals(
                code,
                Verdict(auth = false, server = true, network = false),
                verdict(service(code, 400, ErrorType.Client))
            )
        }
    }

    @Test
    fun `a service-side error or status 429 is a server failure`() {
        assertTrue(UploadFailureClassifier.isServerFailure(service("InternalError", 500, ErrorType.Service)))
        assertTrue(UploadFailureClassifier.isServerFailure(service("Anything", 429, ErrorType.Client)))
    }

    @Test
    fun `a client error with an unknown code is none of the three`() {
        assertEquals(
            Verdict(auth = false, server = false, network = false),
            verdict(service("NoSuchBucket", 404, ErrorType.Client))
        )
    }

    @Test
    fun `a 403 with a service-side error type is both authentication and server`() {
        // NOTE: the categories overlap. RealUploadHandler checks authentication first, so this
        // counts toward sign-out rather than retrying.
        assertEquals(
            Verdict(auth = true, server = true, network = false),
            verdict(service("Forbidden", 403, ErrorType.Service))
        )
    }

    @Test
    fun `any IOException is a network failure, including timeouts`() {
        assertEquals(Verdict(auth = false, server = false, network = true), verdict(IOException("reset")))
        assertTrue(UploadFailureClassifier.isNetworkFailure(SocketTimeoutException("slow")))
    }

    @Test
    fun `a plain runtime exception is none of the three`() {
        assertEquals(
            Verdict(auth = false, server = false, network = false),
            verdict(IllegalStateException("boom"))
        )
    }

    @Test
    fun `an AWS client exception without an IOException cause is not a network failure`() {
        assertFalse(UploadFailureClassifier.isNetworkFailure(AmazonClientException("bad request")))
    }

    @Test
    fun `an authentication error is found anywhere in the cause chain`() {
        val wrapped =
            RuntimeException("outer", IllegalStateException("middle", service("ExpiredToken", 400, ErrorType.Client)))
        assertTrue(UploadFailureClassifier.isAuthenticationFailure(wrapped))
    }

    @Test
    fun `the cause chain is only followed ten levels deep`() {
        fun chain(depth: Int, root: Throwable): Throwable =
            (1..depth).fold(root) { cause, i -> RuntimeException("level $i", cause) }

        // The root is the 11th element with 10 wrappers: out of reach.
        assertFalse(UploadFailureClassifier.isNetworkFailure(chain(10, IOException("deep"))))
        // With 9 wrappers the root is the 10th element: found.
        assertTrue(UploadFailureClassifier.isNetworkFailure(chain(9, IOException("deep"))))
    }

    @Test
    fun `a self-referencing cause does not loop`() {
        val error = object : Exception("loop") {
            override val cause: Throwable get() = this
        }
        assertFalse(UploadFailureClassifier.isAuthenticationFailure(error))
    }
}
