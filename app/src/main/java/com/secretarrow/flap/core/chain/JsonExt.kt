package com.secretarrow.flap.core.chain

import kotlin.math.floor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

// Tolerant JSON accessors for live endpoints whose fields may be strings,
// numbers, nested blocks, or absent — mirrors the parsing policy of the
// Rust core (string-or-number FLOP amounts, nested-or-top-level blocks).
// A JSON null is treated exactly like an absent field everywhere: it never
// surfaces as the literal string "null" (JsonNull is itself a JsonPrimitive).

/** The scalar's text when `parent[key]` is a non-null JSON scalar, else null. */
private fun JsonObject?.scalarContent(key: String): String? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

/** `parent[key]` as a JsonObject, or null when absent/not an object. */
internal fun JsonObject?.obj(key: String): JsonObject? =
    (this as? JsonObject)?.get(key) as? JsonObject
        ?: (this as? JsonObject)?.get(key)?.let { runCatching { it.jsonObject }.getOrNull() }

/** `parent[key]` as a string, or null when absent/not a scalar/JSON null. */
internal fun JsonObject?.str(key: String): String? = scalarContent(key)

/** `parent[key]` as a string-or-number coerced to a decimal string ("0" when absent or JSON null). */
internal fun JsonObject?.numStr(key: String): String = scalarContent(key) ?: "0"

/** Optional variant of [numStr] (null when absent or JSON null). */
internal fun JsonObject?.numStrOrNull(key: String): String? = scalarContent(key)

/** `parent[key]` as a Long, or null when absent/not numeric/JSON null. */
internal fun JsonObject?.longOrNull(key: String): Long? = scalarContent(key)?.toLongOrNull()

/** `parent[key]` as a Double, or null when absent/not numeric/JSON null. */
internal fun JsonObject?.doubleOrNull(key: String): Double? = scalarContent(key)?.toDoubleOrNull()

/**
 * `parent[key]` as a whole-unit Long: FRACTIONAL FLOP amount strings
 * ("53924578.75", "4120000.0") floor to the whole unit instead of parsing
 * to zero and falsely reading as an exhausted budget. Null when absent,
 * JSON null, or not numeric.
 */
internal fun JsonObject?.flooredLongOrNull(key: String): Long? =
    scalarContent(key)?.let { text ->
        text.toLongOrNull() ?: text.toDoubleOrNull()?.let { floor(it).toLong() }
    }

/** `parent[key]` as a Boolean, or null when absent/not boolean. */
internal fun JsonObject?.boolOrNull(key: String): Boolean? =
    ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.let {
        when (it.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

/** First element of `parent[key]` when it is an array of strings/scalars (JSON null → null). */
internal fun JsonObject?.firstString(key: String): String? {
    val element = (this as? JsonObject)?.get(key) ?: return null
    val primitive = element as? JsonPrimitive
    val array = element as? JsonArray
    val first = array?.firstOrNull() as? JsonPrimitive
    return (primitive ?: first)?.takeIf { it !is JsonNull }?.content
}

/** First element of `parent[key]` when it is an array of numbers. */
internal fun JsonObject?.firstLong(key: String): Long? {
    val element = (this as? JsonObject)?.get(key) ?: return null
    val primitive = element as? JsonPrimitive
    val array = element as? JsonArray
    val first = array?.firstOrNull() as? JsonPrimitive
    return primitive?.content?.toLongOrNull() ?: first?.content?.toLongOrNull()
}
