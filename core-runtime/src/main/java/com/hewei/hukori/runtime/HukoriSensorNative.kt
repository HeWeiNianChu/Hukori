package com.hewei.hukori.runtime

import java.io.File
import java.security.MessageDigest

/** Uses the module's already configured JNI library; never a host search-path fallback. */
object HukoriSensorNative {
    data class Prepared(val handle: Long, val writable: Boolean)
    fun prepare(observers: Array<Any>): Prepared {
        require(observers.size in 1..256)
        HukoriNativeMethodLibrary.load()
        val image = File(imagePath())
        require(image.isAbsolute && image.isFile && image.length() in 52..SensorElf.MAX_FILE.toLong())
        fun bytes() = image.inputStream().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) { val n = input.read(buffer); if (n < 0) break; require(out.size() <= SensorElf.MAX_FILE - n); out.write(buffer, 0, n) }
            out.toByteArray()
        }
        val data = bytes()
        val symbols = SensorElf.parse(data)
        val hash = MessageDigest.getInstance("SHA-256").digest(data)
        val handle = create(observers, image.canonicalPath, symbols.bits, symbols.machine, symbols.addresses())
        try {
            check(MessageDigest.getInstance("SHA-256").digest(bytes()).contentEquals(hash)) { "传感器库准备期间发生变化" }
            return Prepared(handle, symbols.symbols[SensorElf.UPDATE] != null ||
                symbols.symbols[SensorElf.ADD] != null && symbols.symbols[SensorElf.RESET] != null)
        } catch (t: Throwable) { destroy(handle); throw t }
    }
    private external fun imagePath(): String
    private external fun create(observers: Array<Any>, path: String, bits: Int, machine: Int, symbols: LongArray): Long
    external fun active(handle: Long, uid: Int): Boolean
    external fun update(handle: Long, uid: Int, mode: Int)
    external fun destroy(handle: Long)
}
