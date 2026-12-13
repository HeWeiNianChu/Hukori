package com.hewei.hukori.nativebridge

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NativeLibraryLoaderTest {
    private fun scenario(block: (File) -> Unit) {
        val root = Files.createTempDirectory("hukori-native-file-test").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
    private fun elf(file: File, bits: Int = 2, machine: Int = 183) = file.apply {
        parentFile.mkdirs()
        writeBytes(ByteArray(20).also {
            it[0] = 127; it[1] = 69; it[2] = 76; it[3] = 70; it[4] = bits.toByte(); it[5] = 1
            it[18] = machine.toByte(); it[19] = (machine ushr 8).toByte()
        })
    }
    @Test fun everyPackagedAbiIsCheckedAgainstTheProcess() = scenario { root ->
        for ((abi, shape) in mapOf("arm64-v8a" to (2 to 183), "armeabi-v7a" to (1 to 40), "x86" to (1 to 3), "x86_64" to (2 to 62))) {
            val file = elf(File(root, "lib$abi.so"), shape.first, shape.second)
            assertEquals(file.canonicalPath, NativeLibraryFile.verify(file.path, listOf(abi)))
            assertTrue(assertThrows(IllegalStateException::class.java) { NativeLibraryFile.verify(file.path, listOf("wrong")) }.message!!.contains("native_abi_mismatch"))
        }
    }
    @Test fun invalidConfigurationFilesAndInstallIdentityAreDiagnosable() = scenario { root ->
        assertThrows(IllegalArgumentException::class.java) { NativeLibraryFile.installed(null, "dexkit") }
        assertThrows(IllegalStateException::class.java) { NativeLibraryFile.verify(File(root, "missing.so").path, listOf("arm64-v8a")) }
        val invalid = File(root, "invalid.so").apply { writeBytes(ByteArray(20)) }
        assertTrue(assertThrows(IllegalStateException::class.java) { NativeLibraryFile.verify(invalid.path, listOf("arm64-v8a")) }.message!!.contains("native_invalid_elf"))
        val apk = File(root, "installed/base.apk").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1)) }
        NativeLibraryFile.verifyInstallation(apk.path, File(apk.parentFile, "lib/arm64").path)
        assertThrows(IllegalStateException::class.java) { NativeLibraryFile.verifyInstallation(apk.path, File(root, "other/lib").path) }
    }
    @Test fun samePathOrAliasReloadIsRejectedBeforeAnyLoadingAndNewInstallIsAllowed() = scenario { root ->
        val old = elf(File(root, "old/libdexkit.so"))
        val next = elf(File(root, "new/libdexkit.so"))
        val loads = ArrayList<String>()
        val library = NativeLibraryLoader({ error("default") }, { loads += it }, { NativeLibraryFile.verify(it, listOf("arm64-v8a")) })
        library.configure(old.path); library.checkReload(old.path) // Configured but not loaded is safe.
        library.load()
        assertThrows(IllegalStateException::class.java) { library.checkReload(old.path) }
        assertThrows(IllegalStateException::class.java) { library.checkReload(File(old.parentFile, "../old/libdexkit.so").path) }
        library.checkReload(next.path)
        library.configure(next.path); library.load()
        assertEquals(listOf(old.canonicalPath), loads) // The old generation remains usable.
    }
    @Test fun validationFailureDoesNotPoisonInitializationAndNeverFallsBack() = scenario { root ->
        val file = elf(File(root, "libdexkit.so"), 1, 40)
        var loads = 0
        val library = NativeLibraryLoader({ error("unsafe fallback") }, { loads++ }, { NativeLibraryFile.verify(it, listOf("arm64-v8a")) })
        library.configure(file.path)
        assertThrows(IllegalStateException::class.java) { library.load() }; assertFalse(library.loaded)
        elf(file); library.load(); library.load(); assertEquals(1, loads)
    }
    @Test fun defaultPathHasNoProvableReloadOwnership() {
        val library = NativeLibraryLoader({}, {})
        library.load()
        assertThrows(IllegalStateException::class.java) { library.checkReload("/another/lib.so") }
    }
}
