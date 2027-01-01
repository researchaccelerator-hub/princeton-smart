package com.screenlake.recorder.upload

import aws.smithy.kotlin.runtime.ClientException
import aws.smithy.kotlin.runtime.ServiceException
import java.net.UnknownHostException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only a real credential rejection may count toward signing a participant out. */
class UploadFailureClassifierTest {

    private fun service(code: String, status: Int, type: ServiceException.ErrorType) =
        awsServiceError(code, status, type)

    @Test
    fun `a rejected token is an authentication failure`() {
        val error = service("NotAuthorizedException", 400, ServiceException.ErrorType.Client)
        assertTrue(UploadFailureClassifier.isAuthenticationFailure(error))
        assertFalse(UploadFailureClassifier.isServerFailure(error))
    }

    @Test
    fun `Cognito throttling is temporary even though it is a 400 client error`() {
        val error = service("TooManyRequestsException", 400, ServiceException.ErrorType.Client)
        assertTrue(UploadFailureClassifier.isServerFailure(error))
        assertFalse(UploadFailureClassifier.isAuthenticationFailure(error))
    }

    @Test
    fun `no network is a network failure, wherever it is in the cause chain`() {
        val error = ClientException("Unable to execute HTTP request", UnknownHostException("cognito"))
        assertTrue(UploadFailureClassifier.isNetworkFailure(error))
        assertFalse(UploadFailureClassifier.isAuthenticationFailure(error))
    }

    @Test
    fun `a network failure wrapped in a setup-looking type is retried, not treated as setup`() {
        val errors = listOf(
            IllegalStateException("request failed", UnknownHostException("s3.amazonaws.com")),
            AwsConfigurationException("could not load the session", java.io.IOException("connection reset")),
            IllegalArgumentException("bad response", java.net.SocketTimeoutException("read timed out")),
            IllegalStateException("engine", aws.smithy.kotlin.runtime.http.HttpException("connect failed"))
        )
        errors.forEach {
            assertTrue(it.toString(), UploadFailureClassifier.isNetworkFailure(it))
            assertFalse(it.toString(), UploadFailureClassifier.isConfigurationFailure(it))
        }
    }

    @Test
    fun `a server error wrapped in a setup-looking type is retried`() {
        val error = IllegalStateException("wrapped", service("SlowDown", 503, ServiceException.ErrorType.Server))

        assertTrue(UploadFailureClassifier.isServerFailure(error))
        assertFalse(UploadFailureClassifier.isConfigurationFailure(error))
    }

    @Test
    fun `a missing or invalid configuration is a configuration failure, never an authentication one`() {
        val errors = listOf(
            AwsConfigurationException("Upload session was not prepared"),
            com.amplifyframework.auth.exceptions.ConfigurationException(
                "no amplifyconfiguration key",
                "fix the config"
            ),
            com.amplifyframework.auth.exceptions.InvalidStateException("Amplify not configured"),
            RuntimeException("wrapped", IllegalArgumentException("invalid region"))
        )
        errors.forEach {
            assertTrue(it.toString(), UploadFailureClassifier.isConfigurationFailure(it))
            assertFalse(it.toString(), UploadFailureClassifier.isAuthenticationFailure(it))
        }
    }

    @Test
    fun `an SDK client that cannot be built is a configuration failure`() {
        val error = IllegalStateException("S3 client could not be built: no bucket")
        assertTrue(UploadFailureClassifier.isConfigurationFailure(error))
        assertFalse(UploadFailureClassifier.isAuthenticationFailure(error))
        assertFalse(UploadFailureClassifier.isServerFailure(error))
    }

    @Test
    fun `a real rejection stays an authentication failure even behind a generic wrapper`() {
        val error =
            IllegalStateException(
                "fetch failed",
                service("NotAuthorizedException", 400, ServiceException.ErrorType.Client)
            )
        assertTrue(UploadFailureClassifier.isAuthenticationFailure(error))
        assertFalse(UploadFailureClassifier.isConfigurationFailure(error))
    }

    @Test
    fun `a timeout is not a configuration failure`() {
        val error = kotlinx.coroutines.CancellationException("Timed out waiting for 15000 ms")
        assertFalse(UploadFailureClassifier.isConfigurationFailure(error))
    }
}
