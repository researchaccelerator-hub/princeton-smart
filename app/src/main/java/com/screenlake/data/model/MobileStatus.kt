package com.screenlake.data.model

import androidx.annotation.Keep
import kotlinx.serialization.Serializable

/**
 * Data class representing the mobile status.
 *
 * @property id The unique identifier of the mobile status.
 * @property createdAt The creation timestamp of the mobile status.
 * @property updatedAt The last updated timestamp of the mobile status.
 * @property allTimeUploads The total number of uploads made by the mobile.
 * @property mobileStatus The current status of the mobile.
 * @property mobileStatusConfirmed Whether the mobile status is confirmed.
 * @property notUploaded The number of items not uploaded.
 * @property tenant The tenant associated with the mobile status.
 * @property uploadsThisWeek The number of uploads made by the mobile this week.
 *
 * Every field has a default because the API may leave any of them out; Gson, which read this
 * before AC-1557 step 4.5, did not require them either.
 */
@Keep
@Serializable
data class MobileStatus(
    val id: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    @Serializable(with = GsonIntSerializer::class) val allTimeUploads: Int = 0,
    val mobileStatus: String? = null,
    @Serializable(with = GsonBooleanSerializer::class) val mobileStatusConfirmed: Boolean = false,
    @Serializable(with = GsonIntSerializer::class) val notUploaded: Int = 0,
    val tenant: String? = null,
    @Serializable(with = GsonIntSerializer::class) val uploadsThisWeek: Int = 0
)
