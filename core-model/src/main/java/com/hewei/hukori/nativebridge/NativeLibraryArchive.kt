package com.hewei.hukori.nativebridge

import java.io.DataInputStream
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** A bounded, generation-owned image for an ordinary app's existing code-cache loading route. */
object NativeLibraryArchive {
    fun read(apk: String, library: String, supportedAbis: List<String>, maxBytes: Int): ByteArray {
        require(maxBytes >= 20)
        return ZipFile(apk).use { zip ->
            val entry = supportedAbis.firstNotNullOfOrNull { zip.getEntry("lib/$it/lib$library.so") }
                ?: error("native_archive_library_missing：$library")
            check(!entry.isDirectory && entry.size in 20..maxBytes.toLong()) { "native_archive_size：${entry.name}" }
            val bytes = ByteArray(entry.size.toInt())
            DataInputStream(zip.getInputStream(entry)).use { input ->
                input.readFully(bytes)
                check(input.read() == -1) { "native_archive_size：${entry.name}" }
            }
            val crc = CRC32().apply { update(bytes) }.value
            check(entry.crc == crc) { "native_archive_crc：${entry.name}" }
            NativeLibraryFile.verifyHeader(bytes, supportedAbis, "$apk!/${entry.name}")
            bytes
        }
    }
}
