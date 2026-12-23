package com.screenlake.recorder.screenshot

import com.screenlake.data.database.ScreenshotState
import com.screenlake.data.database.entity.AccessibilityEventEntity
import com.screenlake.data.database.entity.AppSegmentEntity
import com.screenlake.data.database.entity.LogEventEntity
import com.screenlake.data.database.entity.PackageEventEntity
import com.screenlake.data.database.entity.ScreenshotEntity
import com.screenlake.data.database.entity.SessionEntity
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Characterization of every exported CSV table: header names and order, row field order, and how
 * values are rendered today. These pin current behavior, including quirks, so a refactor cannot
 * silently change the uploaded research data. Changing any expectation here means the exported
 * schema changed and ConstantSettings.DATA_SCHEMA_VERSION must be bumped.
 *
 * Not covered, because the code is private to ZipFileWorker / ScreenCollector: the manifest CSV
 * and the file name patterns.
 */
class DataTransformationCsvCharacterizationTest {

    private lateinit var originalLocale: Locale
    private lateinit var originalZone: TimeZone

    // 2023-11-14 22:13:20 UTC, a Tuesday.
    private val t = 1_700_000_000_000L

    @Before
    fun setUp() {
        originalLocale = Locale.getDefault()
        originalZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun tearDown() {
        Locale.setDefault(originalLocale)
        TimeZone.setDefault(originalZone)
    }

    // ---- screenshot_data_csv ----

    @Test
    fun `screenshot header list and order`() {
        assertEquals(
            "\"id_user\",\"file\",\"zipFileId\",\"apk\",\"id_session\",\"id_segment\",\"app\",\"text\"," +
                "\"weekday\",\"t_epoch_ts_ms\",\"t_natural_utc_ts\",\"t_natural_second_ts\"," +
                "\"t_natural_day_ts\",\"state\"",
            DataTransformation.createScreenshotCsv(emptyList())
                .removeSuffix("\n")
        )
    }

    @Test
    fun `screenshot row for a fully populated capture`() {
        val row = ScreenshotEntity(
            user = "hash1",
            filePath = "/data/files/shot_1.png",
            zipFileId = "image_zip_abc_3.zip",
            currentAppInUse = "com.example.app",
            sessionId = "sess-1",
            appSegmentId = "seg-1",
            currentAppRealNameInUse = "Example",
            text = "hello world",
            epochTimeStamp = t,
            timestamp = "2023-11-14T22:13:20Z",
            state = ScreenshotState.NORMAL
        )

        assertEquals(
            "\"hash1\",\"/data/files/shot_1.png\",\"image_zip_abc_3.zip\",\"com.example.app\",\"sess-1\"," +
                "\"seg-1\",\"Example\",\"hello world\",\"Tue\",\"1700000000000\",\"2023-11-14T22:13:20Z\"," +
                "\"22:13:20\",\"11/14/2023\",\"Normal\"",
            DataTransformation.createScreenshotCsv(listOf(row)).lines()[1]
        )
    }

    @Test
    fun `screenshot row renders nulls as the literal null and state as empty`() {
        // NOTE: null fields are written as the string "null", not an empty cell. A null epoch
        // renders the derived columns for 1970-01-01 UTC while t_epoch_ts_ms is "null".
        assertEquals(
            "\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"Thu\",\"null\"," +
                "\"null\",\"00:00:00\",\"01/01/1970\",\"\"",
            DataTransformation.createScreenshotCsv(listOf(ScreenshotEntity())).lines()[1]
        )
    }

    @Test
    fun `screenshot row keeps empty strings empty`() {
        val row = ScreenshotEntity(user = "", filePath = "", text = "", epochTimeStamp = t, timestamp = "")
        val cells = DataTransformation.createScreenshotCsv(listOf(row)).lines()[1].split(",")

        assertEquals("\"\"", cells[0])
        assertEquals("\"\"", cells[1])
        assertEquals("\"\"", cells[7])
        assertEquals("\"\"", cells[10])
    }

    @Test
    fun `screenshot text with commas quotes and newlines is written raw without escaping`() {
        // NOTE: csvOf wraps every cell in quotes but does not escape embedded quotes or newlines,
        // so such text breaks the row in a strict CSV parser. OCR text is cleaned upstream
        // (ScreenshotData.ocrCleanUp strips quotes, commas, CR and LF), which is why it works today.
        val row = ScreenshotEntity(text = "a,b \"c\"\nd", epochTimeStamp = t)
        val csv = DataTransformation.createScreenshotCsv(listOf(row))

        assertEquals(3, csv.removeSuffix("\n").lines().size)
        assertEquals(
            "\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"a,b \"c\"",
            csv.lines()[1]
        )
        assertEquals("d\",\"Tue\",\"1700000000000\",\"null\",\"22:13:20\",\"11/14/2023\",\"\"", csv.lines()[2])
    }

    @Test
    fun `screenshot rows come out in input order one line each`() {
        val csv = DataTransformation.createScreenshotCsv(
            listOf(
                ScreenshotEntity(user = "b", epochTimeStamp = t),
                ScreenshotEntity(user = "a", epochTimeStamp = t)
            )
        )
        val lines = csv.removeSuffix("\n").lines()

        assertEquals(3, lines.size)
        assertEquals("\"b\"", lines[1].substringBefore(","))
        assertEquals("\"a\"", lines[2].substringBefore(","))
    }

    @Test
    fun `every csv ends with a trailing newline and an empty list gives a header only`() {
        assertEquals(1, DataTransformation.createScreenshotCsv(emptyList()).count { it == '\n' })
        assertEquals(true, DataTransformation.createScreenshotCsv(emptyList()).endsWith("\n"))
    }

    // ---- app_accessibility_data_csv ----

    @Test
    fun `accessibility header and row order`() {
        val event = AccessibilityEventEntity(
            user = "hash1",
            sessionId = "sess-1",
            appIntervalId = "int-1",
            eventType = "CLICKED_EVENT",
            eventTime = t,
            packageName = "com.example.app",
            text = "Send"
        )
        val lines = DataTransformation.createAccessibilityCSVs(listOf(event)).removeSuffix("\n").lines()

        assertEquals(
            "\"id_user\",\"type\",\"t_unix_ts_ms\",\"apk\",\"id_session\",\"id_interval\",\"text\"",
            lines[0]
        )
        assertEquals(
            "\"hash1\",\"CLICKED_EVENT\",\"1700000000000\",\"com.example.app\",\"sess-1\",\"int-1\",\"Send\"",
            lines[1]
        )
    }

    @Test
    fun `accessibility defaults and nulls`() {
        // eventType defaults to "ROOT"; other nulls render as the literal null.
        assertEquals(
            "\"null\",\"ROOT\",\"null\",\"null\",\"null\",\"null\",\"null\"",
            DataTransformation.createAccessibilityCSVs(listOf(AccessibilityEventEntity())).lines()[1]
        )
    }

    @Test
    fun `accessibility columns not exported`() {
        // className, contentDescription, password, isFocused, scroll deltas and r1..r4 are stored
        // but never written to the CSV.
        val event = AccessibilityEventEntity(
            className = "android.widget.Button",
            contentDescription = "desc",
            password = true,
            isFocused = true,
            scrollDeltaX = 5,
            scrollDeltaY = 6
        )
        val row = DataTransformation.createAccessibilityCSVs(listOf(event)).lines()[1]

        assertEquals("\"null\",\"ROOT\",\"null\",\"null\",\"null\",\"null\",\"null\"", row)
    }

    // ---- session_data_csv ----

    @Test
    fun `session header list and order`() {
        assertEquals(
            "\"id_user\",\"session_start\",\"session_end\",\"id_session\",\"seconds_since_last_active_ms\"," +
                "\"session_duration_ms\",\"session_count_per_day\",\"interval\",\"id_panel\",\"id_tenant\"," +
                "\"t_natural_second_session_start\",\"t_natural_day_session_start\"," +
                "\"t_natural_second_session_end\",\"t_natural_day_session_end\",\"stop_reason\"",
            DataTransformation.createSessionJson(emptyList()).removeSuffix("\n")
        )
    }

    @Test
    fun `session row for a populated session`() {
        val session = SessionEntity(
            user = "hash1",
            sessionStartEpoch = t,
            sessionEndEpoch = t + 90_000L,
            sessionStart = "2023-11-14T22:13:20Z",
            sessionEnd = "2023-11-14T22:14:50Z",
            sessionId = "sess-1",
            secondsSinceLastActive = 12L,
            sessionDuration = 90_000L,
            sessionCountPerDay = 2,
            fps = 0.5,
            panelId = "panel-1",
            tenantId = "tenant-1",
            stopReason = "USER_STOP"
        )

        assertEquals(
            "\"hash1\",\"2023-11-14T22:13:20Z\",\"2023-11-14T22:14:50Z\",\"sess-1\",\"12\",\"90000\",\"2\"," +
                "\"0.5\",\"panel-1\",\"tenant-1\",\"22:13:20\",\"11/14/2023\",\"22:14:50\",\"11/14/2023\"," +
                "\"USER_STOP\"",
            DataTransformation.createSessionJson(listOf(session)).lines()[1]
        )
    }

    @Test
    fun `session defaults nulls and unknown stop reason`() {
        // fps defaults to 0.0 (the "interval" column); null epochs format as 1970-01-01 UTC;
        // a null stop reason is exported as UNKNOWN, unlike every other null (which is "null").
        assertEquals(
            "\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"0.0\",\"null\",\"null\"," +
                "\"00:00:00\",\"01/01/1970\",\"00:00:00\",\"01/01/1970\",\"UNKNOWN\"",
            DataTransformation.createSessionJson(listOf(SessionEntity(stopReason = null))).lines()[1]
        )
        assertEquals(
            "UNKNOWN",
            DataTransformation.createSessionJson(listOf(SessionEntity())).lines()[1].split(",").last().trim('"')
        )
    }

    @Test
    fun `session does not export the epoch columns raw`() {
        // sessionStartEpoch / sessionEndEpoch appear only as formatted time and date columns.
        val row = DataTransformation.createSessionJson(listOf(SessionEntity(sessionStartEpoch = t))).lines()[1]

        assertEquals(false, row.contains("1700000000000"))
    }

    // ---- app_segment_data_csv ----

    @Test
    fun `app segment header list and order`() {
        assertEquals(
            "\"apk\",\"t_unix_ts_segment_start\",\"duration_segment_ms\",\"id_session\",\"id_segment\"," +
                "\"apk_prev_1\",\"apk_prev_2\",\"apk_prev_3\",\"apk_prev_4\",\"apk_next_1\",\"id_user\"",
            DataTransformation.createAppSegmentCSV(emptyList()).removeSuffix("\n")
        )
    }

    @Test
    fun `app segment row for a populated segment`() {
        val seg = AppSegmentEntity(
            appTitle = "com.example.app",
            appSegmentStart = t,
            appSegmentEnd = t + 5_000L,
            appSegmentDuration = 5_000L,
            sessionId = "sess-1",
            appPrev1 = "p1",
            appSegmentId = "seg-1",
            appPrev2 = "p2",
            appPrev3 = "p3",
            appPrev4 = "p4",
            appNext1 = "n1",
            userId = "hash1"
        )

        assertEquals(
            "\"com.example.app\",\"1700000000000\",\"5000\",\"sess-1\",\"seg-1\",\"p1\",\"p2\",\"p3\",\"p4\"," +
                "\"n1\",\"hash1\"",
            DataTransformation.createAppSegmentCSV(listOf(seg)).lines()[1]
        )
    }

    @Test
    fun `app segment nulls render as the literal null and segment end is not exported`() {
        assertEquals(
            "\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"null\",\"null\"",
            DataTransformation.createAppSegmentCSV(listOf(AppSegmentEntity(appSegmentEnd = t))).lines()[1]
        )
    }

    // ---- package_event_data_csv (header and one row are also in DataTransformationPackageEventTest) ----

    @Test
    fun `package event isReplacing true and null event time`() {
        val event = PackageEventEntity(
            user = "hash1",
            packageName = "com.example.app",
            appName = "Example",
            eventType = "UNINSTALLED",
            eventTime = null,
            isReplacing = true
        )

        assertEquals(
            "\"hash1\",\"com.example.app\",\"Example\",\"UNINSTALLED\",\"null\",\"true\"",
            DataTransformation.createPackageEventCSV(listOf(event)).lines()[1]
        )
    }

    // ---- log_data csv ----

    @Test
    fun `log header and row order`() {
        val log = LogEventEntity(event = "UPLOAD", msg = "ok", user = "hash1", timestamp = "2023-11-14 22:13:20")
        val lines = DataTransformation.getAndSaveLogs(listOf(log)).removeSuffix("\n").lines()

        assertEquals("\"event\",\"msg\",\"user\",\"timestamp\"", lines[0])
        assertEquals("\"UPLOAD\",\"ok\",\"hash1\",\"2023-11-14 22:13:20\"", lines[1])
    }

    @Test
    fun `log null timestamp and embedded quote are written as is`() {
        // NOTE: a null timestamp becomes the string "null" and a quote in msg is not escaped.
        val log = LogEventEntity(event = "E", msg = "say \"hi\"", user = "u", timestamp = null)

        assertEquals("\"E\",\"say \"hi\"\",\"u\",\"null\"", DataTransformation.getAndSaveLogs(listOf(log)).lines()[1])
    }

    @Test
    fun `log empty list gives header only`() {
        assertEquals("\"event\",\"msg\",\"user\",\"timestamp\"\n", DataTransformation.getAndSaveLogs(emptyList()))
    }
}
