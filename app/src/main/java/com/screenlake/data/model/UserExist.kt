package com.screenlake.data.model

import androidx.annotation.Keep
import kotlinx.serialization.Serializable

/**
 * Data class representing the user existence status.
 *
 * @property message Indicates whether the user exists.
 */
@Keep
@Serializable
data class UserExist(@Serializable(with = GsonBooleanSerializer::class) val message: Boolean = false)
