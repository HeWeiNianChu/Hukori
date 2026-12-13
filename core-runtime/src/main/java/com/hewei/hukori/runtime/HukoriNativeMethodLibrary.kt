package com.hewei.hukori.runtime

import android.os.Build
import com.hewei.hukori.nativebridge.NativeLibraryArchive
import com.hewei.hukori.nativebridge.NativeLibraryFile
import com.hewei.hukori.nativebridge.NativeLibraryLoader
import java.io.File
import java.util.UUID

/** Critical processes use PackageManager files. Ordinary targets retain their own code-cache copy. */
object HukoriNativeMethodLibrary {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private class ApplicationSource(val apk: String, val directory: () -> File, var bytes: ByteArray? = null)
    private var source: ApplicationSource? = null
    private var applicationConfigured = false
    private fun processAbis() = (if (android.os.Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS).toList()
    private val library = NativeLibraryLoader({ loadApplicationCopy() }, { System.load(it) }, { path ->
        NativeLibraryFile.verify(path, processAbis())
    })
    @Volatile private var usesInstalled = false
    val installedLoaded: Boolean get() = usesInstalled && library.loaded
    fun configureInstalled(directory: String?) = synchronized(library) {
        if (!library.loaded) {
            library.configure(NativeLibraryFile.installed(directory, "hukori_method_lookup"))
            usesInstalled = true
            source = null
        }
    }
    fun configureApplication(apk: String, directory: () -> File) = synchronized(library) {
        if (!library.loaded) {
            check(!usesInstalled) { "native_route_already_configured" }
            // Context may not exist yet. Preserve this generation's small JNI image while
            // its APK still exists; never pair old Java code with a newly installed library.
            val next = ApplicationSource(apk, directory)
            applicationConfigured = true
            source = next // A capture failure remains bound to this APK and can recover.
            next.bytes = NativeLibraryArchive.read(apk, "hukori_method_lookup", processAbis(), MAX_BYTES)
        }
    }
    fun releasePreparation() = synchronized(library) {
        // Called only once module work has actually retired. This does not unload native.
        source = null
    }
    fun checkReload(directory: String?) {
        if (installedLoaded) library.checkReload(NativeLibraryFile.installed(directory, "hukori_method_lookup"))
    }
    fun load() = library.load()
    private fun loadApplicationCopy() {
        val prepared = source ?: run {
            check(!applicationConfigured) { "native_generation_retired" }
            return System.loadLibrary("hukori_method_lookup")
        }
        val bytes = prepared.bytes ?: NativeLibraryArchive.read(prepared.apk, "hukori_method_lookup", processAbis(), MAX_BYTES)
            .also { prepared.bytes = it }
        val directory = prepared.directory()
        check(directory.isDirectory||directory.mkdirs()){"native_cache_unavailable"}
        val output=File(directory,"method-${UUID.randomUUID()}.so")
        try {
            output.outputStream().use { it.write(bytes) }
            check(output.setReadable(true,true)&&output.setWritable(false,false)&&output.setExecutable(true,true))
            NativeLibraryFile.verify(output.path, processAbis())
            System.load(output.absolutePath)
            source = null
        } finally {
            // dlopen owns the mapping; unlinking avoids accumulating one file per generation.
            output.delete()
        }
    }
}
