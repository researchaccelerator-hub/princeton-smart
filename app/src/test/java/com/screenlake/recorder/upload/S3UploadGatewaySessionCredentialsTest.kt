package com.screenlake.recorder.upload

import aws.smithy.kotlin.runtime.time.Instant
import com.amplifyframework.auth.AWSCredentials
import com.amplifyframework.auth.AWSTemporaryCredentials
import com.amplifyframework.auth.AuthSession
import com.amplifyframework.auth.cognito.AWSCognitoAuthSession
import com.amplifyframework.auth.exceptions.SessionExpiredException
import com.amplifyframework.auth.result.AuthSessionResult
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the gateway turns an Amplify session into the AWS credentials that sign uploads. */
class S3UploadGatewaySessionCredentialsTest {

    // The session's constructor is internal to Amplify, so it is mocked.
    private fun session(credentials: AuthSessionResult<AWSCredentials>, signedIn: Boolean = true) =
        mockk<AWSCognitoAuthSession> {
            every { awsCredentialsResult } returns credentials
            every { isSignedIn } returns signedIn
        }

    private fun failureOf(block: () -> Unit): Throwable? = runCatching { block() }.exceptionOrNull()

    @Test
    fun `temporary credentials are converted with their session token`() {
        val temporary =
            AWSTemporaryCredentials("AKIDEXAMPLE", "secret", "session-token", Instant.fromEpochSeconds(2_000_000_000))

        val credentials = S3UploadGateway.credentialsFrom(session(AuthSessionResult.success(temporary)))

        assertEquals("AKIDEXAMPLE", credentials.accessKeyId)
        assertEquals("secret", credentials.secretAccessKey)
        assertEquals("session-token", credentials.sessionToken)
    }

    @Test
    fun `an error in the session's credential result is thrown as it is`() {
        val error = SessionExpiredException("expired", "sign in again")

        val thrown = failureOf { S3UploadGateway.credentialsFrom(session(AuthSessionResult.failure(error))) }

        // Thrown unchanged, so the failure classifier sees the Amplify type (an auth failure).
        assertSame(error, thrown)
    }

    @Test
    fun `a session with no credential value is a configuration error`() {
        val thrown = failureOf { S3UploadGateway.credentialsFrom(session(AuthSessionResult.success(null))) }

        assertTrue(thrown.toString(), thrown is AwsConfigurationException)
    }

    @Test
    fun `long-lived credentials without a session token are not used`() {
        val permanent = mockk<AWSCredentials>()

        val thrown = failureOf { S3UploadGateway.credentialsFrom(session(AuthSessionResult.success(permanent))) }

        assertTrue(thrown.toString(), thrown is AwsConfigurationException)
    }

    @Test
    fun `a session that is not a Cognito session is a configuration error`() {
        val other = mockk<AuthSession> { every { isSignedIn } returns true }

        val thrown = failureOf { S3UploadGateway.credentialsFrom(other) }

        assertTrue(thrown.toString(), thrown is AwsConfigurationException)
    }

    @Test
    fun `valid guest credentials of a signed-out session are refused`() {
        val temporary =
            AWSTemporaryCredentials("AKIDGUEST", "secret", "session-token", Instant.fromEpochSeconds(2_000_000_000))

        val thrown = failureOf {
            S3UploadGateway.credentialsFrom(session(AuthSessionResult.success(temporary), signedIn = false))
        }

        // Not signed in: nothing to sign an upload with, whatever credentials the pool gave.
        assertTrue(thrown.toString(), thrown is com.amplifyframework.auth.exceptions.SignedOutException)
    }
}
