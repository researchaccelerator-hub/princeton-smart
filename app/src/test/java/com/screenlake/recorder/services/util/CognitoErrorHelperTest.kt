package com.screenlake.recorder.services.util

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.amplifyframework.auth.cognito.exceptions.service.CodeExpiredException
import com.amplifyframework.auth.cognito.exceptions.service.CodeMismatchException
import com.amplifyframework.auth.cognito.exceptions.service.UserNotFoundException
import com.amplifyframework.auth.cognito.exceptions.service.UsernameExistsException
import com.amplifyframework.auth.exceptions.UnknownException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Sign-up error text comes from string resources (so it can be translated) and keeps the
 * original English wording.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class CognitoErrorHelperTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun usernameExistsUsesTheOriginalEnglishText() {
        assertEquals(
            "This username is already taken. Please choose a different username or try logging in if this is your account.",
            CognitoErrorHelper.getReadableMessage(context, Exception("UsernameExistsException: taken"))
        )
    }

    @Test
    fun connectionClosedIsMappedFromTheCause() {
        val error = Exception("failed", Exception("HTTP request: connection closed"))
        assertEquals(
            "Please connect to the internet and try again",
            CognitoErrorHelper.getReadableMessage(context, error)
        )
    }

    @Test
    fun codeMismatchUsesTheOriginalEnglishText() {
        assertEquals(
            "The verification code you entered doesn't match the one we sent. Please check your code or request a new one.",
            CognitoErrorHelper.getReadableMessage(context, Exception("CodeMismatchException"))
        )
    }

    @Test
    fun lambdaExceptionsShareOneMessage() {
        val expected = "There was an unexpected error with our authentication service. Please try again later."
        assertEquals(expected, CognitoErrorHelper.getReadableMessage(context, Exception("UnexpectedLambdaException")))
        assertEquals(
            expected,
            CognitoErrorHelper.getReadableMessage(context, Exception("UserLambdaValidationException"))
        )
    }

    @Test
    fun unknownErrorKeepsTheOriginalMessageInTheFallback() {
        assertEquals(
            "An error occurred: something odd",
            CognitoErrorHelper.getReadableMessage(context, Exception("something odd"))
        )
    }

    @Test
    fun unknownErrorWithoutAMessageSaysUnknown() {
        assertEquals(
            "An error occurred: Unknown error",
            CognitoErrorHelper.getReadableMessage(context, RuntimeException())
        )
    }

    // Amplify reports the problem in the exception class, and its message text is different
    // (for example "User already exists"), so matching must use the class name too.

    @Test
    fun amplifyUsernameExistsIsMatchedByClass() {
        assertEquals(
            "This username is already taken. Please choose a different username or try logging in if this is your account.",
            CognitoErrorHelper.getReadableMessage(
                context,
                UsernameExistsException(Exception("User already exists"))
            )
        )
    }

    @Test
    fun amplifyUserNotFoundIsMatchedByClass() {
        assertEquals(
            "We couldn't find your user account. Please check your username or email address.",
            CognitoErrorHelper.getReadableMessage(
                context,
                UserNotFoundException(Exception("User does not exist."))
            )
        )
    }

    @Test
    fun amplifyCodeMismatchIsMatchedByClass() {
        assertEquals(
            "The verification code you entered doesn't match the one we sent. Please check your code or request a new one.",
            CognitoErrorHelper.getReadableMessage(
                context,
                CodeMismatchException(Exception("Invalid verification code provided, please try again."))
            )
        )
    }

    @Test
    fun httpRequestFailureInTheCauseMeansNoInternet() {
        val error = Exception("Sign in failed", Exception("Unable to execute HTTP request: timeout"))
        assertEquals(
            "Please connect to the internet and try again",
            CognitoErrorHelper.getReadableMessage(context, error)
        )
    }

    @Test
    fun anHttpEngineErrorWithNoIoCauseMeansNoInternet() {
        // What uploads classify as a network failure reads as one at sign-in too.
        val error = UnknownException("Sign in failed", aws.smithy.kotlin.runtime.http.HttpException("connect failed"))
        assertEquals(
            "Please connect to the internet and try again",
            CognitoErrorHelper.getReadableMessage(context, error)
        )
    }

    @Test
    fun anIoErrorInTheCauseMeansNoInternet() {
        val error = UnknownException("Sign in failed", UnknownHostException("cognito-idp.us-east-1.amazonaws.com"))
        assertEquals(
            "Please connect to the internet and try again",
            CognitoErrorHelper.getReadableMessage(context, error)
        )
    }

    @Test
    fun amplifyExpiredCodeIsMatchedByItsNewClassName() {
        assertEquals(
            "The verification code has expired. Please request a new code and try again.",
            CognitoErrorHelper.getReadableMessage(context, CodeExpiredException(Exception("Invalid code provided")))
        )
    }

    @Test
    fun signUpMessageForAnExistingAccountExplainsHowToGetTheCodeAgain() {
        assertEquals(
            "This username is already taken. Please choose a different username or try logging in if this is your account. " +
                "If your account is not confirmed, log in normally with your email and password and your confirmation code will be re-sent.",
            CognitoErrorHelper.getSignUpMessage(
                context,
                UsernameExistsException(Exception("User already exists"))
            )
        )
    }

    @Test
    fun signUpMessageForOtherErrorsHasNoExtraHint() {
        assertEquals(
            "Please connect to the internet and try again",
            CognitoErrorHelper.getSignUpMessage(context, Exception("x", Exception("HTTP request: connection closed")))
        )
    }
}
