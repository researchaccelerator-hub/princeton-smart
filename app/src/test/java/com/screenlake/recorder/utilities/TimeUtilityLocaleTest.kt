package com.screenlake.recorder.utilities

import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Timestamps written to uploaded data, file names and the database must not change with the
 * phone's language. A zh-TW phone must still produce "Tue", and a Thai phone must still produce
 * Gregorian years and ASCII digits.
 */
class TimeUtilityLocaleTest {

    private lateinit var originalLocale: Locale
    private lateinit var originalZone: TimeZone

    // 2023-11-14 22:13:20 UTC, a Tuesday.
    private val instant = 1_700_000_000_000L

    private val taiwan: Locale = Locale.forLanguageTag("zh-TW")
    private val thaiBuddhist: Locale = Locale.forLanguageTag("th-TH-u-ca-buddhist-nu-thai")

    @Before
    fun setUp() {
        originalLocale = Locale.getDefault()
        originalZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun tearDown() {
        Locale.setDefault(originalLocale)
        TimeZone.setDefault(originalZone)
    }

    private fun assertDataFormatsAreStable(locale: Locale) {
        Locale.setDefault(locale)
        assertEquals("Tue", TimeUtility.getFormattedDay(instant))
        assertEquals("22:13:20", TimeUtility.getFormattedHhMmSs(instant))
        assertEquals("11/14/2023", TimeUtility.getFormattedDate(instant))
        assertTrue(
            TimeUtility.getCurrentTimeForSQL().matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}"))
        )
        assertTrue(
            TimeUtility.getFormattedScreenCaptureTime().matches(
                Regex("[0-9]{4}_[0-9]{2}_[0-9]{2}_[0-9]{2}_[0-9]{2}_[0-9]{2}_[0-9]{3}")
            )
        )
        assertEquals(1_700_000_000L, TimeUtility.convertToEpochTime("2023-11-14T22:13:20.000Z"))
        assertTrue(TimeUtility.validateUTCString("2023-11-14T22:13:20.000Z"))
    }

    @Test
    fun dataFormatsDoNotChangeOnATraditionalChinesePhone() = assertDataFormatsAreStable(taiwan)

    @Test
    fun dataFormatsDoNotChangeOnAThaiPhoneWithBuddhistCalendarAndThaiDigits() = assertDataFormatsAreStable(thaiBuddhist)

    @Test
    fun displayTimeFollowsThePhoneLanguage() {
        Locale.setDefault(thaiBuddhist)
        val shown = TimeUtility.getFormattedHhMmSsForDisplay(instant)
        assertNotEquals("22:13:20", shown) // Thai digits
        Locale.setDefault(Locale.US)
        assertEquals("22:13:20", TimeUtility.getFormattedHhMmSsForDisplay(instant))
    }
}
