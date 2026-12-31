package com.screenlake.data.model

import kotlinx.serialization.json.Json

/**
 * Reads the JSON the app receives from its APIs and builds from accessibility events. Configured to
 * read what Gson read before AC-1557 step 4.5 (pinned in JsonParsingPinTest):
 * - unknown keys are ignored;
 * - quoted booleans and numbers, and other loose input, are accepted;
 * - a null for a property with a default gives the default.
 */
internal val receivedJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
}
