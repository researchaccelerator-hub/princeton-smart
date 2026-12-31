package com.screenlake.data.model

import androidx.annotation.Keep
import kotlinx.serialization.Serializable

@Keep
@Serializable
data class SimpleResponse(val message: String? = null)
