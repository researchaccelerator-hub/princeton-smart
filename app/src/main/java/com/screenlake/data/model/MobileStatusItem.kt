package com.screenlake.data.model

import androidx.annotation.Keep
import kotlinx.serialization.Serializable

/**
 * Data class representing a list of mobile status items.
 *
 * @property items The list of mobile status items.
 */
@Keep
@Serializable
data class MobileStatusItem(val items: List<MobileStatus?> = emptyList())
