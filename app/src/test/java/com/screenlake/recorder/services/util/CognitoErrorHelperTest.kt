package com.screenlake.recorder.services.util

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
        assertEquals(expected, CognitoErrorHelper.getReadableMessage(context, Exception("UserLambdaValidationException")))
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
}
