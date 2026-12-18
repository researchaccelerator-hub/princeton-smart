package com.screenlake.recorder.services.util

import android.content.Context
import com.screenlake.R

/**
 * Provides human-readable, translatable error messages for AWS Cognito Auth exceptions.
 */
object CognitoErrorHelper {

    /**
     * Converts AWS Cognito exceptions to user-friendly messages from string resources.
     */
    fun getReadableMessage(context: Context, exception: Exception): String {
        val message = exception.message
        val id = when {
            message?.contains("UsernameExistsException") == true -> R.string.cognito_error_username_exists
            exception.cause?.message?.contains("HTTP request: connection closed") == true -> R.string.cognito_error_no_internet
            message?.contains("InvalidPasswordException") == true -> R.string.cognito_error_invalid_password
            message?.contains("InvalidParameterException") == true -> R.string.cognito_error_invalid_parameter
            message?.contains("CodeMismatchException") == true -> R.string.cognito_error_code_mismatch
            message?.contains("ExpiredCodeException") == true -> R.string.cognito_error_code_expired
            message?.contains("TooManyRequestsException") == true -> R.string.cognito_error_too_many_requests
            message?.contains("NotAuthorizedException") == true -> R.string.cognito_error_not_authorized
            message?.contains("ResourceNotFoundException") == true -> R.string.cognito_error_user_not_found
            message?.contains("UnexpectedLambdaException") == true ||
                message?.contains("UserLambdaValidationException") == true -> R.string.cognito_error_service_unexpected
            message?.contains("AliasExistsException") == true -> R.string.cognito_error_alias_exists
            message?.contains("LimitExceededException") == true -> R.string.cognito_error_limit_exceeded
            message?.contains("UserNotConfirmedException") == true -> R.string.cognito_error_not_confirmed
            message?.contains("CodeDeliveryFailureException") == true -> R.string.cognito_error_code_delivery
            else -> null
        }
        if (id != null) return context.getString(id)
        // The detail is the SDK's own (English) text; only the surrounding sentence is translated.
        return context.getString(
            R.string.cognito_error_generic,
            message ?: context.getString(R.string.cognito_error_unknown)
        )
    }
}
