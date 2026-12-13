package com.hewei.hukori.nativebridge

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class NativeLibraryArchiveTest {
    private fun scenario(block: (File) -> Unit) {
        val root = Files.createTempDirectory("hukori-native-archive-").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
    private fun elf(size: Int = 64, bits: Int = 2, machine: Int = 183) = ByteArray(size).also {
        it[0] = 127; it[1] = 69; it[2] = 76; it[3] = 70; it[4] = bits.toByte(); it[5] = 1
        it[18] = machine.toByte(); it[19] = (machine ushr 8).toByte()
    }
    private fun archive(file: File, entries: Map<String, ByteArray>, stored: Boolean = false) {
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry("lib/$name/libfixture.so").apply {
                    if (stored) {
                        method = ZipEntry.STORED; size = bytes.size.toLong(); compressedSize = size
                        crc = CRC32().apply { update(bytes) }.value
                    }
                })
                zip.write(bytes); zip.closeEntry()
            }
        }
    }
    @Test fun preparedBytesRemainBoundToTheirGenerationAfterApkReplacement() = scenario { root ->
        val apk = File(root, "base.apk")
        val old = elf().apply { this[28] = 11 }
        val next = elf().apply { this[28] = 22 }
        archive(apk, mapOf("arm64-v8a" to old))
        val prepared = NativeLibraryArchive.read(apk.path, "fixture", listOf("arm64-v8a"), 128)
        assertTrue(apk.delete())
        archive(apk, mapOf("arm64-v8a" to next))
        assertArrayEquals(old, prepared)
        assertArrayEquals(next, NativeLibraryArchive.read(apk.path, "fixture", listOf("arm64-v8a"), 128))
    }
    @Test fun selectsTheProcessAbiAndRejectsWrongContentsWithoutFallback() = scenario { root ->
        val apk = File(root, "base.apk")
        val arm32 = elf(bits = 1, machine = 40)
        archive(apk, mapOf("arm64-v8a" to elf(), "armeabi-v7a" to arm32))
        assertArrayEquals(arm32, NativeLibraryArchive.read(apk.path, "fixture", listOf("armeabi-v7a"), 128))
        assertTrue(assertThrows(IllegalStateException::class.java) {
            NativeLibraryArchive.read(apk.path, "fixture", listOf("x86"), 128)
        }.message!!.contains("native_archive_library_missing"))
        archive(apk, mapOf("arm64-v8a" to arm32))
        assertTrue(assertThrows(IllegalStateException::class.java) {
            NativeLibraryArchive.read(apk.path, "fixture", listOf("arm64-v8a"), 128)
        }.message!!.contains("native_abi_mismatch"))
    }
    @Test fun invalidSizesAndHeadersDoNotPublishAnImageAndCanBeCorrected() = scenario { root ->
        val apk = File(root, "base.apk")
        for (bytes in listOf(ByteArray(0), ByteArray(19), elf(256), ByteArray(64))) {
            archive(apk, mapOf("arm64-v8a" to bytes))
            assertThrows(IllegalStateException::class.java) {
                NativeLibraryArchive.read(apk.path, "fixture", listOf("arm64-v8a"), 128)
            }
        }
        val corrected = elf()
        archive(apk, mapOf("arm64-v8a" to corrected))
        assertArrayEquals(corrected, NativeLibraryArchive.read(apk.path, "fixture", listOf("arm64-v8a"), 128))
    }
    @Test fun corruptPayloadIsRejectedEvenWhenItsElfHeaderRemainsValid() = scenario { root ->
        val apk = File(root, "base.apk")
        val bytes = elf().apply { this[30] = 91 }
        archive(apk, mapOf("arm64-v8a" to bytes), stored = true)
        val encoded = apk.readBytes()
        val payload = (0..encoded.size - bytes.size).single { i -> bytes.indices.all { encoded[i + it] == bytes[it] } }
        encoded[payload + 30] = 92
        apk.writeBytes(encoded)
        assertTrue(assertThrows(IllegalStateException::class.java) {
            NativeLibraryArchive.read(apk.path, "fixture", listOf("arm64-v8a"), 128)
        }.message!!.contains("native_archive_crc"))
    }
}
