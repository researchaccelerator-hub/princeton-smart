package com.screenlake.data.model

import androidx.annotation.Keep
import kotlinx.serialization.Serializable

/**
 * Data class representing a list of user existence items.
 *
 * @property items The list of user existence items.
 */
@Keep
@Serializable
data class UserExistItem(val items: List<UserExist?> = emptyList())
