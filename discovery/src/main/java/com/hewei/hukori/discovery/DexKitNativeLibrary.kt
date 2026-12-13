package com.hewei.hukori.discovery

import android.os.Build
import android.os.Process
import com.hewei.hukori.nativebridge.NativeLibraryFile
import com.hewei.hukori.nativebridge.NativeLibraryLoader

/** PackageManager owns the executable library; module loading must not execute system data files. */
object DexKitNativeLibrary {
    private val library = NativeLibraryLoader({ System.loadLibrary("dexkit") }, { System.load(it) }, { path ->
        NativeLibraryFile.verify(path, (if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS).toList())
    })
    val loaded: Boolean get() = library.loaded
    fun configure(nativeLibraryDirectory: String?) = library.configure(NativeLibraryFile.installed(nativeLibraryDirectory, "dexkit"))
    fun checkReload(nativeLibraryDirectory: String?) {
        if (loaded) library.checkReload(NativeLibraryFile.installed(nativeLibraryDirectory, "dexkit"))
    }
    fun load() = library.load()
}

internal typealias DexKitLibraryLoader = NativeLibraryLoader
