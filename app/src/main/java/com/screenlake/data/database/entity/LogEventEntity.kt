package com.screenlake.data.database.entity

import androidx.annotation.Keep
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.screenlake.recorder.utilities.TimeUtility

@Keep
@Entity(tableName = "log_event_table")
class LogEventEntity(
    val event: String,
    var msg: String,
    val user: String,
    var timestamp: String? = TimeUtility.getCurrentTimeForSQL()
) {
    @PrimaryKey(autoGenerate = true)
    var id: Int? = null
}
