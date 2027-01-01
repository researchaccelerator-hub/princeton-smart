package com.screenlake.data

import com.screenlake.data.database.entity.UserEntity
import com.screenlake.data.enums.BehavioralEvents
import com.screenlake.data.repository.AmplifyRepository
import com.screenlake.recorder.authentication.UserExistsCheck
import com.screenlake.recorder.services.util.AccessibilityEventUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins how the app reads the JSON it receives (AC-1557 step 4.5). Written against Gson and passed
 * there, then kept unchanged for the move to kotlinx.serialization, so any difference in what the
 * app reads fails here. Nothing the app sends goes through a JSON library: the two PATCH bodies are
 * fixed strings and uploads are files.
 */
class JsonParsingPinTest {

    // --- /mobile-status (AmplifyRepository.getMobileStatus) ---

    private val fullStatus = """
        {"items":[{"id":"ms-1","createdAt":"2026-12-01","updatedAt":"2026-12-02","allTimeUploads":12,
        "mobileStatus":"TERMINATED","mobileStatusConfirmed":false,"notUploaded":3,"tenant":"acme",
        "uploadsThisWeek":4,"somethingNew":"ignored"},{"id":"ms-2"}],"count":2}
    """.trimIndent()

    @Test
    fun `mobile status reads the first item and ignores unknown fields`() {
        val status = AmplifyRepository.parseMobileStatus(fullStatus)!!

        assertEquals("ms-1", status.id)
        assertEquals("TERMINATED", status.mobileStatus)
        assertEquals(false, status.mobileStatusConfirmed)
        assertEquals(12, status.allTimeUploads)
        assertEquals(3, status.notUploaded)
        assertEquals(4, status.uploadsThisWeek)
        assertEquals("acme", status.tenant)
    }

    @Test
    fun `an item with only the fields the app uses is still read`() {
        // A panelist-status check only needs mobileStatus and id to act on a TERMINATED panelist.
        val status = AmplifyRepository.parseMobileStatus("""{"items":[{"id":"ms-1","mobileStatus":"TERMINATED"}]}""")

        assertEquals("ms-1", status?.id)
        assertEquals("TERMINATED", status?.mobileStatus)
    }

    @Test
    fun `no items, no body or null items give no status`() {
        assertNull(AmplifyRepository.parseMobileStatus("""{"items":[]}"""))
        assertNull(AmplifyRepository.parseMobileStatus("{}"))
        assertNull(AmplifyRepository.parseMobileStatus("""{"items":null}"""))
        assertNull(AmplifyRepository.parseMobileStatus(null))
        assertNull(AmplifyRepository.parseMobileStatus(""))
    }

    @Test
    fun `a malformed mobile status throws`() {
        assertThrows(Exception::class.java) { AmplifyRepository.parseMobileStatus("""{"items":[{"id":""") }
    }

    // --- PATCH answers (AmplifyRepository.patch) ---

    @Test
    fun `counters accept whole numbers written as decimals or strings`() {
        val status = AmplifyRepository.parseMobileStatus(
            """{"items":[{"id":"ms-1","mobileStatus":"TERMINATED","allTimeUploads":12.0,""" +
                """"notUploaded":"3.0","uploadsThisWeek":"4"}]}"""
        )!!
        assertEquals(12, status.allTimeUploads)
        assertEquals(3, status.notUploaded)
        assertEquals(4, status.uploadsThisWeek)
    }

    @Test
    fun `a counter that is not a whole number throws`() {
        assertThrows(Exception::class.java) {
            AmplifyRepository.parseMobileStatus("""{"items":[{"id":"ms-1","allTimeUploads":12.5}]}""")
        }
    }

    @Test
    fun `a quoted confirmed flag reads true only for true, in any case`() {
        fun confirmed(value: String) = AmplifyRepository.parseMobileStatus(
            """{"items":[{"id":"ms-1","mobileStatus":"TERMINATED","mobileStatusConfirmed":$value}]}"""
        )!!.mobileStatusConfirmed
        assertTrue(confirmed("\"TRUE\""))
        assertFalse(confirmed("\"maybe\""))
        assertTrue(confirmed("true"))
    }

    @Test
    fun `a null body or a null first item gives no status`() {
        assertNull(AmplifyRepository.parseMobileStatus("null"))
        assertNull(AmplifyRepository.parseMobileStatus("""{"items":[null]}"""))
    }

    @Test
    fun `a null PATCH answer is not a success`() {
        assertFalse(AmplifyRepository.isSuccessResponse("null"))
    }

    @Test
    fun `only a Success message counts as success`() {
        assertTrue(AmplifyRepository.isSuccessResponse("""{"message":"Success"}"""))
        assertTrue(AmplifyRepository.isSuccessResponse("""{"message":"Success","extra":1}"""))
        assertFalse(AmplifyRepository.isSuccessResponse("""{"message":"Failed"}"""))
        assertFalse(AmplifyRepository.isSuccessResponse("""{"message":"success"}"""))
        assertFalse(AmplifyRepository.isSuccessResponse("{}"))
        assertFalse(AmplifyRepository.isSuccessResponse(""))
    }

    @Test
    fun `a malformed PATCH answer throws, which the caller treats as a failure`() {
        assertThrows(Exception::class.java) { AmplifyRepository.isSuccessResponse("""{"message":""") }
    }

    // --- user-exists check (UserExistsCheck.isTaken) ---

    @Test
    fun `the email is taken only when the first item says true`() {
        assertTrue(UserExistsCheck.isTaken("""{"items":[{"message":true}]}"""))
        assertTrue(UserExistsCheck.isTaken("""{"items":[{"message":true,"extra":"x"}],"count":1}"""))
        assertTrue(UserExistsCheck.isTaken("""{"items":[{"message":"true"}]}"""))
        assertFalse(UserExistsCheck.isTaken("""{"items":[{"message":false}]}"""))
        assertFalse(UserExistsCheck.isTaken("""{"items":[{"message":false},{"message":true}]}"""))
        assertFalse(UserExistsCheck.isTaken("""{"items":[]}"""))
        assertFalse(UserExistsCheck.isTaken("{}"))
        assertFalse(UserExistsCheck.isTaken(""))
        assertFalse(UserExistsCheck.isTaken(null))
        assertFalse(UserExistsCheck.isTaken("not json"))
        assertFalse(UserExistsCheck.isTaken("""{"items":[{"message":"maybe"}]}"""))
    }

    // --- accessibility events (AccessibilityEventUtils) ---

    /** convertEventToString's output for a clicked button on API 34+ (from AccessibilityEventUtilsTest). */
    private val clickedButton =
        """{"EventType":"TYPE_VIEW_CLICKED","EventTime":"0","PackageName":"com.example.app",""" +
            """"MovementGranularity":"0","Action":"0","ContentChangeTypes":"[]","Text":"[Click Me]",""" +
            """"ContentDescription":"null","ItemCount":"-1","CurrentItemIndex":"-1","Enabled":"false",""" +
            """"Password":"false","Checked":"false","FullScreen":"false","Scrollable":"false",""" +
            """"ImportantForAccessibility":"false","AccessibilityDataSensitive":"false","BeforeText":"null",""" +
            """"FromIndex":"-1","ToIndex":"-1","ScrollX":"0","ScrollY":"0","MaxScrollX":"0","MaxScrollY":"0",""" +
            """"ScrollDeltaX":"-1","ScrollDeltaY":"-1","AddedCount":"-1","RemovedCount":"-1",""" +
            """"ParcelableData":"null","DisplayId":"-1 ]","recordCount":"0"}"""

    @Test
    fun `later items with loose booleans do not change whether the email is taken`() {
        assertTrue(UserExistsCheck.isTaken("""{"items":[{"message":true},{"message":"maybe"}]}"""))
        assertTrue(UserExistsCheck.isTaken("""{"items":[{"message":"TRUE"}]}"""))
        assertFalse(UserExistsCheck.isTaken("""{"items":[{"message":1}]}"""))
        assertTrue(UserExistsCheck.isTaken("""{"items":[{"message":true},{"message":01}]}"""))
        assertTrue(UserExistsCheck.isTaken("""{"items":[{"message":true},{"message":1.}]}"""))
        assertTrue(UserExistsCheck.isTaken("""{"items":[{"message":true},{"message":+1}]}"""))
        assertFalse(UserExistsCheck.isTaken("null"))
    }

    private fun parse(json: String) = AccessibilityEventUtils.convertStringToAccessibilityEvent(
        json,
        BehavioralEvents.SESSION_OVER,
        UserEntity(emailHash = "hash"),
        "session",
        "interval"
    )

    @Test
    fun `a real event string maps its known keys and keeps defaults for the rest`() {
        val event = parse(clickedButton)!!

        assertEquals("com.example.app", event.packageName)
        assertEquals("[Click Me]", event.text)
        // The literal text "null", not a null value.
        assertEquals("null", event.contentDescription)
        // Quoted booleans and numbers are read as values.
        assertEquals(false, event.password)
        assertEquals(-1, event.scrollDeltaX)
        assertEquals(-1, event.scrollDeltaY)
        // ClassName never reaches the string for a real event, and IsFocused is not in it.
        assertNull(event.className)
        assertNull(event.isFocused)
        // Fields the string does not carry keep the entity's defaults.
        assertEquals("ROOT", event.eventType)
        assertEquals(-1, event.r1)
        assertNull(event.id)
        // Set by convertStringToAccessibilityEvent itself.
        assertEquals("hash", event.user)
        assertEquals("session", event.accessibilitySessionId)
        assertEquals("interval", event.appIntervalId)
        assertEquals(BehavioralEvents.SESSION_OVER, event.behavorType)
    }

    @Test
    fun `quoted and unquoted values, and a repeated key, are read the same way`() {
        val json = """{"Password":true,"IsFocused":"true","ScrollDeltaX":"5","ScrollDeltaY":7,"Text":"a","Text":"b"}"""
        val event = parse(json)!!

        assertEquals(true, event.password)
        assertEquals(true, event.isFocused)
        assertEquals(5, event.scrollDeltaX)
        assertEquals(7, event.scrollDeltaY)
        assertEquals("b", event.text)
    }

    @Test
    fun `a scroll delta written as a whole decimal is read`() {
        assertEquals(12, parse("""{"ScrollDeltaX":"12.0","ScrollDeltaY":3.0}""")?.scrollDeltaX)
        assertEquals(3, parse("""{"ScrollDeltaX":"12.0","ScrollDeltaY":3.0}""")?.scrollDeltaY)
    }

    @Test
    fun `an unquoted number for a boolean drops the event`() {
        assertNull(parse("""{"Password":1}"""))
        assertNull(parse("""{"Password":-0.5e3}"""))
    }

    @Test
    fun `an unquoted word that is not JSON number syntax reads as a false boolean`() {
        assertEquals(false, parse("""{"Password":01,"PackageName":"p"}""")?.password)
        assertEquals(false, parse("""{"Password":NaN,"PackageName":"p"}""")?.password)
    }

    @Test
    fun `a semicolon is read as a comma`() {
        assertEquals("com.example.app", parse("""{"PackageName":"com.example.app";"Text":"x"}""")?.packageName)
    }

    @Test
    fun `an unreadable event string gives no event`() {
        assertNull(parse("""{"ScrollDeltaX":"not a number"}"""))
        assertNull(parse("not json"))
    }

    @Test
    fun `a quoted boolean that is not true reads as false instead of dropping the event`() {
        assertEquals(false, parse("""{"Password":"maybe","PackageName":"com.example.app"}""")?.password)
    }

    @Test
    fun `an empty event string gives no event`() {
        assertNull(parse(""))
    }
}
