package com.screenlake.data.model

/** The screenshot counters on the Stats screen, read in one query. */
data class ScreenshotCounts(
    val total: Int = 0,
    val restricted: Int = 0,
    val unrestricted: Int = 0,
    val ocrComplete: Int = 0,
    val noAppSegment: Int = 0
)

/** What the Stats screen shows from `screenshot_table`. */
data class ScreenshotStats(val counts: ScreenshotCounts = ScreenshotCounts(), val byApp: List<AppStat> = emptyList())
