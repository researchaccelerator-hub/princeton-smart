package com.screenlake.recorder.upload

import aws.smithy.kotlin.runtime.ServiceException
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import com.amplifyframework.auth.cognito.exceptions.service.LimitExceededException
import com.amplifyframework.auth.cognito.exceptions.service.TooManyRequestsException
import com.amplifyframework.auth.exceptions.ConfigurationException
import com.amplifyframework.auth.exceptions.InvalidStateException
import com.amplifyframework.auth.exceptions.NotAuthorizedException
import com.amplifyframework.auth.exceptions.SessionExpiredException
import com.amplifyframework.auth.exceptions.SignedOutException
import com.amplifyframework.auth.exceptions.ValidationException
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Sorts AWS and network errors by type and error code instead of by message text, so an
 * offline phone or a server error is never mistaken for expired credentials.
 *
 * AWS errors arrive in two forms: the AWS SDK for Kotlin's [ServiceException], with an error
 * code and the HTTP response, and Amplify Auth's own exception types, which may wrap one.
 * The whole cause chain is checked.
 */
object UploadFailureClassifier {

    private val AUTH_ERROR_CODES = setOf(
        "NotAuthorizedException",
        "ExpiredToken",
        "ExpiredTokenException",
        "InvalidClientTokenId",
        "InvalidAccessKeyId",
        "SignatureDoesNotMatch",
        "AccessDenied",
        "TokenRefreshRequired"
    )

    /**
     * The app's own setup is at fault, not the participant's credentials: a missing or invalid
     * Amplify or bucket configuration, Amplify not configured, or an SDK client that could not be
     * built (IllegalState/IllegalArgument). It never counts toward a forced sign-out. A real
     * authentication signal elsewhere in the chain still wins, since that is not a setup problem,
     * and so does a network or server signal, which is retried: the SDK wraps a dropped
     * connection in generic types, so an IllegalStateException around an UnknownHostException is
     * a network failure, not a setup one. Only when the chain has neither is it setup.
     */
    fun isConfigurationFailure(error: Throwable): Boolean = !isAuthenticationFailure(error) &&
        !isNetworkFailure(error) &&
        !isServerFailure(error) &&
        causes(error).any {
            it is AwsConfigurationException ||
                it is ConfigurationException ||
                it is InvalidStateException ||
                it is ValidationException ||
                // A timeout is a CancellationException, itself an IllegalStateException: not setup.
                (it is IllegalStateException && it !is CancellationException) ||
                it is IllegalArgumentException
        }

    /**
     * A network problem anywhere in the cause chain: retry later, credentials are not at fault.
     * IOException covers UnknownHostException and SocketTimeoutException; the SDK's HTTP engine
     * reports connection failures as its own HttpException.
     */
    fun isNetworkFailure(error: Throwable): Boolean = causes(error).any { it is IOException || it is HttpException }

    /** AWS rejected the identity, or Amplify has no usable session: refresh or sign in again. */
    fun isAuthenticationFailure(error: Throwable): Boolean = causes(error).any {
        it is NotAuthorizedException ||
            it is SessionExpiredException ||
            it is SignedOutException ||
            (it is ServiceException && (it.errorCode() in AUTH_ERROR_CODES || it.statusCode() in AUTH_STATUS_CODES))
    }

    private val AUTH_STATUS_CODES = setOf(401, 403)

    private val THROTTLING_ERROR_CODES = setOf(
        "TooManyRequestsException",
        "ThrottlingException",
        "Throttling",
        "RequestLimitExceeded",
        "SlowDown",
        "LimitExceededException"
    )

    /**
     * An AWS server-side error (5xx) or throttling: retry later. Cognito reports throttling as
     * HTTP 400 client errors, so it is recognized by error code or by Amplify's exception type.
     */
    fun isServerFailure(error: Throwable): Boolean = causes(error).any {
        it is TooManyRequestsException || it is LimitExceededException || (it is ServiceException && it.isRetryLater())
    }

    private fun ServiceException.isRetryLater(): Boolean {
        val status = statusCode()
        return sdkErrorMetadata.errorType == ServiceException.ErrorType.Server ||
            status == 429 ||
            (status != null && status in 500..599) ||
            errorCode() in THROTTLING_ERROR_CODES
    }

    private fun ServiceException.errorCode(): String? = sdkErrorMetadata.errorCode

    private fun ServiceException.statusCode(): Int? =
        (sdkErrorMetadata.protocolResponse as? HttpResponse)?.status?.value

    private fun causes(error: Throwable): Sequence<Throwable> =
        generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.take(10)
}
