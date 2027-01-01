package com.screenlake.recorder.services.util

import android.content.Context
import com.screenlake.R
import com.screenlake.recorder.upload.UploadFailureClassifier

/**
 * Provides human-readable, translatable error messages for AWS Cognito Auth exceptions, so the
 * participant sees support text in their own language instead of the sign-in service's English.
 */
object CognitoErrorHelper {

    /**
     * Converts AWS Cognito exceptions to user-friendly messages from string resources.
     *
     * Amplify puts the problem in the exception class (for example
     * `AuthException$UsernameExistsException`) and uses different wording in the message, so both
     * the class name and the message are checked.
     */
    fun getReadableMessage(context: Context, exception: Exception): String {
        val message = exception.message
        val identity = "${exception.javaClass.name} ${message.orEmpty()}"
        fun has(name: String) = identity.contains(name)

        val id = when {
            has("UsernameExistsException") -> R.string.cognito_error_username_exists

            isOffline(exception) -> R.string.cognito_error_no_internet

            has("InvalidPasswordException") -> R.string.cognito_error_invalid_password

            has("InvalidParameterException") -> R.string.cognito_error_invalid_parameter

            has("CodeMismatchException") -> R.string.cognito_error_code_mismatch

            has("ExpiredCodeException") || has("CodeExpiredException") -> R.string.cognito_error_code_expired

            has("TooManyRequestsException") -> R.string.cognito_error_too_many_requests

            has("NotAuthorizedException") -> R.string.cognito_error_not_authorized

            has("ResourceNotFoundException") || has("UserNotFoundException") -> R.string.cognito_error_user_not_found

            has(
                "UnexpectedLambdaException"
            ) || has("UserLambdaValidationException") -> R.string.cognito_error_service_unexpected

            has("AliasExistsException") -> R.string.cognito_error_alias_exists

            has(
                "LimitExceededException"
            ) || has("FailedAttemptsLimitExceededException") -> R.string.cognito_error_limit_exceeded

            has("UserNotConfirmedException") -> R.string.cognito_error_not_confirmed

            has("CodeDeliveryFailureException") -> R.string.cognito_error_code_delivery

            else -> null
        }
        if (id != null) return context.getString(id)
        // The detail is the SDK's own (English) text; only the surrounding sentence is translated.
        return context.getString(
            R.string.cognito_error_generic,
            message ?: context.getString(R.string.cognito_error_unknown)
        )
    }

    /**
     * Like [getReadableMessage], and when the account already exists also explains how to get
     * the confirmation code again (the account may have been created but never confirmed).
     */
    fun getSignUpMessage(context: Context, exception: Exception): String {
        val message = getReadableMessage(context, exception)
        return if ("${exception.javaClass.name} ${exception.message.orEmpty()}".contains("UsernameExistsException")) {
            message + " " + context.getString(R.string.signup_account_exists_hint)
        } else {
            message
        }
    }

    /**
     * The request never reached Cognito: a network failure as uploads classify one (an I/O or
     * HTTP engine error in the cause chain, [UploadFailureClassifier.isNetworkFailure]), or the
     * AWS SDK's "Unable to execute HTTP request" wording.
     */
    private fun isOffline(exception: Exception): Boolean {
        if (UploadFailureClassifier.isNetworkFailure(exception)) return true
        var cause: Throwable? = exception.cause
        while (cause != null) {
            if (cause.message?.contains("HTTP request") == true) return true
            cause = cause.cause
        }
        return false
    }
}
