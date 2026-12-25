package dev.dsh.whale.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

val WireJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

val JsonElement?.objectOrNull: JsonObject? get() = this as? JsonObject
val JsonElement?.arrayOrNull: JsonArray? get() = this as? JsonArray
val JsonElement?.stringOrNull: String?
    get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
val JsonElement?.boolOrNull: Boolean? get() = (this as? JsonPrimitive)?.booleanOrNull
val JsonElement?.longOrNull: Long? get() = (this as? JsonPrimitive)?.longOrNull
val JsonElement?.doubleOrNull: Double? get() = (this as? JsonPrimitive)?.doubleOrNull

fun JsonObject.string(key: String): String? = this[key].stringOrNull
fun JsonObject.long(key: String): Long? = this[key].longOrNull
fun JsonObject.int(key: String): Int? = long(key)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
fun JsonObject.bool(key: String): Boolean? = this[key].boolOrNull
fun JsonObject.obj(key: String): JsonObject? = this[key].objectOrNull
fun JsonObject.array(key: String): JsonArray? = this[key].arrayOrNull
fun JsonObject.requireString(key: String): String = string(key)
    ?: throw EnvelopeException.Malformed("missing string field $key")
fun emptyPayload(): JsonObject = JsonObject(emptyMap())
fun JsonElement?.orNullObject(): JsonElement = this ?: JsonNull
