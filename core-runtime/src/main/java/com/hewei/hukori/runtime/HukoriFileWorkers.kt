package com.hewei.hukori.runtime

import android.os.Build
import android.os.Process
import android.system.Os
import com.hewei.hukori.files.FileWatchSession
import com.hewei.hukori.files.FileManager
import com.hewei.hukori.files.FileStartupException
import com.hewei.hukori.files.FileStartupException.Stage
import com.hewei.hukori.files.FileWorkerImage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/** The installed generation owns its bytes. Only the separate worker executes the image. */
object HukoriFileWorkers {
    private class Source(private var resolve: (() -> Pair<String, File>)?) {
        @Volatile var prepared: Prepared? = null
        @Volatile var failure: FileStartupException? = null
        @Synchronized fun capture(): Prepared {
            prepared?.let { return it }
            try {
                val (apk, directory) = requireNotNull(resolve).invoke()
                val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
                return Prepared(FileWorkerImage.capture(File(apk), abis), directory).also {
                    prepared = it; failure = null; resolve = null
                }
            } catch (error: Exception) {
                throw FileStartupException(Stage.IMAGE_CAPTURE, error.message ?: error.javaClass.simpleName, error)
                    .also { failure = it }
            }
        }
    }
    private data class Prepared(val image: FileWorkerImage, val directory: File)
    @Volatile private var source: Source? = null

    fun configure(prepareNow: Boolean = true, resolve: () -> Pair<String, File>) {
        val next = Source(resolve)
        // A file-only preparation error must not disable unrelated automation during module loading.
        if (prepareNow) try { next.capture() } catch (_: FileStartupException) { }
        source = next
    }

    /** Called after the owning generation stops admission; existing launchers retain their own image. */
    fun releasePrepared() { source = null }

    fun create(su: () -> String): FileManager? = launcher(su, false)?.let { FileManager(it, FileManager::managedPath, true) }

    fun watch(su: () -> String, watches: List<FileWatchSession.Watch>, event: (FileWatchSession.Event) -> Unit,
              problem: (String) -> Unit): FileWatchSession = FileWatchSession.open(
        requireNotNull(launcher(su, true)) { "File worker image has not been prepared" }, watches, true, event, problem)

    private fun launcher(su: () -> String, watch: Boolean): FileManager.Launcher? {
        val captured = source ?: return null
        val launcher = object : FileManager.Launcher {
            @Volatile private var ownedSource: Source? = captured
            @Volatile private var rootCommand: (() -> String)? = su
            private val bootstraps = ConcurrentHashMap<java.lang.Process, File>()
            override fun description(): String {
                val image = ownedSource?.prepared?.image
                return "callerUid=${Process.myUid()}, callerPid=${Process.myPid()}, abi=${image?.abi ?: "unprepared"}, image=${image?.sha256 ?: "unprepared"}"
            }
            override fun start(): java.lang.Process {
                val state = ownedSource ?: throw FileStartupException(Stage.RETIRED, "File generation is retired", null)
                val prepared = state.capture()
                val executable = try { prepare(prepared) } catch (error: Exception) {
                    throw FileStartupException(Stage.IMAGE_PREPARE, error.message ?: error.javaClass.simpleName, error)
                }
                try {
                    val command = requireNotNull(rootCommand).invoke().trim()
                    require(command.isNotEmpty() && command.length <= 1024) { "Configured Root command is empty or too long" }
                    // system_server cannot execute shell_exec before Root authorization. Start
                    // the configured su directly; only its authorized child interprets the payload.
                    val argv = ShellSessions.parseArgv(command)
                    require(argv.first().isNotEmpty()) { "Configured Root executable is empty" }
                    return ProcessBuilder(argv + listOf("-c", "exec ${quote(executable.absolutePath)}${if (watch) " --watch" else ""}"))
                        .start().also { bootstraps[it] = executable }
                } catch (error: Exception) {
                    if (!executable.delete() && executable.exists()) error.addSuppressed(IOException("Bootstrap cleanup failed"))
                    throw FileStartupException(Stage.ROOT_LAUNCH, error.message ?: error.javaClass.simpleName, error)
                }
            }
            override fun releaseBootstrap(process: java.lang.Process) {
                val file = bootstraps[process] ?: return
                if (!file.delete() && file.exists()) throw IOException("Native file bootstrap cleanup failed")
                bootstraps.remove(process, file)
            }
            @Synchronized override fun close() {
                var failure: Exception? = null
                bootstraps.keys.toList().forEach { process ->
                    try { releaseBootstrap(process) } catch (error: Exception) {
                        if (failure == null) failure = error else failure!!.addSuppressed(error)
                    }
                }
                failure?.let { throw it }
                ownedSource = null; rootCommand = null
            }
        }
        return launcher
    }

    private fun prepare(prepared: Prepared): File {
        val directory = prepared.directory
        check(directory.isDirectory || directory.mkdirs()) { "File worker directory unavailable" }
        require(!Files.isSymbolicLink(directory.toPath())) { "File worker directory cannot be a symlink" }
        Os.chmod(directory.absolutePath, 448)
        val temp = File.createTempFile("hukori-files-", ".worker", directory)
        try {
            prepared.image.write(temp)
            Os.chmod(temp.absolutePath, 320)
            return temp
        } catch (error: Exception) {
            if (!temp.delete() && temp.exists()) error.addSuppressed(IOException("Bootstrap cleanup failed"))
            throw error
        }
    }
    private fun quote(text: String) = "'" + text.replace("'", "'\\''") + "'"
}
