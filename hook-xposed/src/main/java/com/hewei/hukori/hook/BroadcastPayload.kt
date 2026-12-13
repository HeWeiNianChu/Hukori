package com.hewei.hukori.hook

import android.content.Intent
import com.hewei.hukori.model.BroadcastMode
import kotlinx.serialization.json.*

/** Capture only requested scalar Extras while the platform still owns the Intent. */
internal object BroadcastPayload {
    private const val MAX_FIELDS = 512
    private const val MAX_EXTRA_BYTES = 128 * 1024
    private fun jsonBytes(value: String): Int = 2 + value.sumOf { ch -> when {
        ch == '"' || ch == '\\' -> 2
        ch.code < 32 -> 6
        ch.code < 128 -> 1
        ch.code < 2048 -> 2
        else -> 3 // Surrogate pairs are conservatively counted as six bytes.
    } }
    data class Capture(val values: Map<String, JsonElement>, val truncated: Boolean)
    fun capture(intent: Intent, action: String, keys: Set<String>, mode: BroadcastMode,
        senderUid: Int?, senderPackage: String?): Capture {
        var truncated = action.length > 256
        val bundle = if (keys.isEmpty()) null else runCatching { intent.extras }.getOrElse { truncated = true; null }
        var bytes = 2
        val extras = buildMap<String, JsonElement> {
            for (key in keys) {
                if (size >= MAX_FIELDS) { truncated = true; break }
                @Suppress("DEPRECATION")
                val value = runCatching { bundle?.get(key) }.getOrElse { truncated = true; null }
                val captured = when (value) {
                    null -> JsonNull
                    is String -> { if (value.length > 2048) truncated = true; JsonPrimitive(value.take(2048)) }
                    is Float -> if (value.isFinite()) JsonPrimitive(value) else { truncated = true; JsonNull }
                    is Double -> if (value.isFinite()) JsonPrimitive(value) else { truncated = true; JsonNull }
                    is Byte, is Short, is Int, is Long -> JsonPrimitive(value as Number)
                    is Boolean -> JsonPrimitive(value)
                    is Char -> JsonPrimitive(value.toString())
                    else -> { truncated = true; JsonNull }
                }
                val cost = jsonBytes(key) + 2 + if (captured.isString) jsonBytes(captured.content) else 32
                if (bytes + cost > MAX_EXTRA_BYTES) { truncated = true; break }
                bytes += cost
                put(key, captured)
            }
        }
        return Capture(mapOf("action" to JsonPrimitive(action.take(256)),
            "broadcastMode" to JsonPrimitive(mode.name),
            "senderPackage" to (senderPackage?.let(::JsonPrimitive) ?: JsonNull),
            "senderUid" to (senderUid?.takeIf { it >= 0 }?.let(::JsonPrimitive) ?: JsonNull),
            "targetPackage" to JsonPrimitive(intent.`package` ?: intent.component?.packageName.orEmpty()),
            "extras" to JsonObject(extras)), truncated)
    }
}
