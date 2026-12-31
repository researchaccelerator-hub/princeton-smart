package com.screenlake.data.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive

/**
 * Reads the JSON the app receives from its APIs and builds from accessibility events. Configured to
 * read what Gson read before AC-1557 step 4.5 (pinned in JsonParsingPinTest):
 * - unknown keys are ignored;
 * - quoted booleans and numbers, and other loose input, are accepted;
 * - a null for a property with a default gives the default.
 * Int and Boolean properties also need [GsonIntSerializer] and [GsonBooleanSerializer].
 */
internal val receivedJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
}

/**
 * An Int as Gson read one: a number or a string holding one, where a whole decimal such as 12.0
 * counts. Throws for anything else, including a fraction or a value out of range.
 */
internal fun JsonPrimitive.gsonInt(): Int {
    content.toIntOrNull()?.let { return it }
    val number = content.toDoubleOrNull() ?: throw SerializationException("$content is not a number")
    val whole = number.toInt()
    if (whole.toDouble() != number) throw SerializationException("$content is not a whole Int")
    return whole
}

/**
 * JSON number syntax, which is how Gson told an unquoted number from an unquoted word. Anything else,
 * such as 01, 1., +1 or NaN, Gson read as a word.
 */
private val jsonNumber = Regex("""-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")

/**
 * A Boolean as Gson read one: a quoted value is true only when it says "true" in any case, and an
 * unquoted word other than true or false reads as false. An unquoted number throws.
 */
internal fun JsonPrimitive.gsonBoolean(): Boolean = when {
    isString -> content.equals("true", ignoreCase = true)
    content.equals("true", ignoreCase = true) -> true
    content.equals("false", ignoreCase = true) -> false
    jsonNumber.matches(content) -> throw SerializationException("$content is not a Boolean")
    else -> false
}

private fun Decoder.primitive(): JsonPrimitive {
    val json = this as? JsonDecoder ?: throw SerializationException("Only JSON is supported")
    return json.decodeJsonElement() as? JsonPrimitive ?: throw SerializationException("Expected a single value")
}

/** Reads an Int with [gsonInt]. */
internal object GsonIntSerializer : KSerializer<Int> {
    override val descriptor = PrimitiveSerialDescriptor("GsonInt", PrimitiveKind.INT)

    override fun deserialize(decoder: Decoder): Int = decoder.primitive().gsonInt()

    override fun serialize(encoder: Encoder, value: Int) = encoder.encodeInt(value)
}

/** Reads a Boolean with [gsonBoolean]. */
internal object GsonBooleanSerializer : KSerializer<Boolean> {
    override val descriptor = PrimitiveSerialDescriptor("GsonBoolean", PrimitiveKind.BOOLEAN)

    override fun deserialize(decoder: Decoder): Boolean = decoder.primitive().gsonBoolean()

    override fun serialize(encoder: Encoder, value: Boolean) = encoder.encodeBoolean(value)
}
