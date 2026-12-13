package com.hewei.hukori.model

import java.io.OutputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.encodeToStream

/** Exact legacy wire budget, without retaining a String/byte array or decoding a local request.
 * Runs once in preparation/read workers, never during a window frame or input callback. */
object UiPayloadBudget {
    @OptIn(ExperimentalSerializationApi::class)
    fun <T> check(serializer: SerializationStrategy<T>, value: T, maxBytes: Int = DialogCapabilities.MAX_BYTES, maxDepth: Int = 96) {
        val output = object : OutputStream() {
            var bytes = 0
            var depth = 0
            var quoted = false
            var escaped = false
            override fun write(b: Int) {
                require(++bytes <= maxBytes) { "界面数据超过大小预算" }
                val c = b and 255
                if (quoted) {
                    if (escaped) escaped = false
                    else if (c == 92) escaped = true
                    else if (c == 34) quoted = false
                } else when (c) {
                    34 -> quoted = true
                    123, 91 -> require(++depth <= maxDepth) { "界面数据嵌套过深" }
                    125, 93 -> depth--
                }
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                require(len <= maxBytes - bytes) { "界面数据超过大小预算" }
                bytes += len
                for (i in off until off + len) {
                    val c=b[i].toInt() and 255
                    if(quoted) {
                        if(escaped)escaped=false
                        else if(c==92)escaped=true
                        else if(c==34)quoted=false
                    } else when(c) {
                        34 -> quoted=true
                        123,91 -> require(++depth<=maxDepth) { "界面数据嵌套过深" }
                        125,93 -> depth--
                    }
                }
            }
        }
        Wire.json.encodeToStream(serializer, value, output)
    }
}
