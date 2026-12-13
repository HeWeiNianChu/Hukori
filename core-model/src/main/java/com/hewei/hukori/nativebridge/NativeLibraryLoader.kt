package com.hewei.hukori.nativebridge

import java.io.File
import java.io.DataInputStream

/** Shared state only; System.load must remain in the library owner's ClassLoader. No JNI here. */
class NativeLibraryLoader(
    private val loadDefault: () -> Unit,
    private val loadInstalled: (String) -> Unit,
    private val verifyInstalled: (String) -> String = { it },
) {
    @Volatile var loaded = false
        private set
    private var installedPath: String? = null
    private var loadedPath: String? = null

    @Synchronized fun configure(path: String?) {
        require(!path.isNullOrBlank()) { "native_directory_missing：模块必须提供已安装的原生库路径" }
        if (!loaded) installedPath = path
    }
    fun load() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val path = installedPath?.let(verifyInstalled)
            if (path == null) loadDefault() else loadInstalled(path)
            loadedPath = path
            loaded = true
            installedPath = null
        }
    }
    /** Old native libraries may remain owned until their ClassLoader is collected. Never guess dlclose timing. */
    @Synchronized fun checkReload(nextPath: String?) {
        if (!loaded) return
        require(!nextPath.isNullOrBlank()) { "native_reload_directory_missing" }
        val next = verifyInstalled(nextPath)
        val previous = loadedPath?.let(::File)
        check(previous != null && previous.canonicalPath != File(next).canonicalPath &&
            (!previous.exists() || !java.nio.file.Files.isSameFile(previous.toPath(), File(next).toPath()))) {
            "native_reload_requires_new_installation：原生库仍由旧模块持有，需要新安装目录或正常重启目标进程"
        }
    }
}

/** Read-only validation of PackageManager-owned ELF files; never chmod, copy or unlink these files. */
object NativeLibraryFile {
    fun installed(directory: String?, library: String): String {
        require(!directory.isNullOrBlank()) { "native_directory_missing：$library" }
        return File(directory, "lib$library.so").absolutePath
    }
    fun verify(path: String, supportedAbis: List<String>): String {
        val file = File(path).canonicalFile
        check(file.isFile && file.canRead() && file.length() >= 20) { "native_file_unavailable：$file" }
        val header = ByteArray(20)
        DataInputStream(file.inputStream()).use { it.readFully(header) }
        verifyHeader(header, supportedAbis, file.path)
        return file.path
    }
    internal fun verifyHeader(header: ByteArray, supportedAbis: List<String>, identity: String) {
        check(header.size >= 20) { "native_invalid_elf：$identity" }
        check(header[0] == 127.toByte() && header[1] == 69.toByte() && header[2] == 76.toByte() &&
            header[3] == 70.toByte() && header[5] == 1.toByte()) { "native_invalid_elf：$identity" }
        val bits = header[4].toInt()
        val machine = (header[18].toInt() and 255) or ((header[19].toInt() and 255) shl 8)
        val abi = when (bits to machine) {
            1 to 40 -> "armeabi-v7a"; 2 to 183 -> "arm64-v8a"; 1 to 3 -> "x86"; 2 to 62 -> "x86_64"
            else -> "unknown($bits,$machine)"
        }
        check(abi in supportedAbis) { "native_abi_mismatch：$identity 为 $abi，进程要求 ${supportedAbis.joinToString()}" }
    }
    fun verifyInstallation(apk: String, directory: String?) {
        require(!directory.isNullOrBlank()) { "native_directory_missing" }
        val root = (File(apk).canonicalFile.parentFile ?: error("native_installation_mismatch")).toPath()
        check(File(apk).isFile && File(directory).canonicalFile.toPath().startsWith(root)) { "native_installation_mismatch" }
    }
}
