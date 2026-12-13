package com.hewei.hukori.discovery

import com.hewei.hukori.model.Wire
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Optional, process-safe publication of independent descriptors. Never stores a native result. */
internal class DexResultCache(private val directory: File, private val limit: Int) {
    fun read(key: String): JsonObject? = runCatching {
        val file = File(directory, "$key.json")
        if (!file.isFile || file.length() !in 1..16_384) return null
        val text = file.inputStream().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(output.size() + count <= 16_384) { "cache_size" }
                output.write(buffer, 0, count)
            }
            output.toString(Charsets.UTF_8.name())
        }
        val envelope = Wire.json.parseToJsonElement(text).jsonObject
        check(envelope.getValue("key").jsonPrimitive.content == key)
        val body = envelope.getValue("body").jsonObject
        check(envelope.getValue("sha256").jsonPrimitive.content == dexHash(body.toString().toByteArray()))
        body
    }.getOrNull()

    fun write(key: String, body: JsonObject) {
        // Cache errors cannot invalidate an already verified result; concurrent writers use distinct staging files.
        runCatching {
            check(directory.isDirectory || directory.mkdirs())
            val text = buildJsonObject {
                put("key", key); put("body", body); put("sha256", dexHash(body.toString().toByteArray()))
            }.toString()
            check(text.toByteArray().size <= 16_384)
            val temporary = File.createTempFile("hukori-dex-", ".tmp", directory)
            try {
                temporary.outputStream().use { it.write(text.toByteArray()); it.fd.sync() }
                Files.move(temporary.toPath(), File(directory, "$key.json").toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { temporary.delete() }
        }
    }
    fun prune() {
        runCatching { directory.listFiles()?.filter { it.isFile && it.name.matches(Regex("[0-9a-f]{64}\\.json")) }
            ?.sortedByDescending { it.lastModified() }?.drop(limit)?.forEach { it.delete() } }
    }
}

internal fun SystemDexMatch.toCacheJson() = buildJsonObject {
    put("path", path); put("entry", entry)
    put("method", buildJsonObject {
        put("owner", descriptor.owner); put("name", descriptor.name); put("result", descriptor.result)
        put("parameters", JsonArray(descriptor.parameters.map(::JsonPrimitive)))
    })
}

internal fun JsonObject.toDexMatch(): SystemDexMatch {
    val method = getValue("method").jsonObject
    val descriptor = SystemMethodDescriptor(method.getValue("owner").jsonPrimitive.content,
        method.getValue("name").jsonPrimitive.content, method.getValue("parameters").jsonArray.map { it.jsonPrimitive.content },
        method.getValue("result").jsonPrimitive.content)
    check(descriptor.owner.isNotBlank() && descriptor.name.isNotBlank() && descriptor.result.isNotBlank() &&
        descriptor.parameters.size <= 128 && descriptor.parameters.all { it.isNotBlank() }) { "invalid_cached_signature" }
    return SystemDexMatch(getValue("path").jsonPrimitive.content, getValue("entry").jsonPrimitive.content, descriptor)
}
