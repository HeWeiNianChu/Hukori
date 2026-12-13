package com.hewei.hukori.runtime

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.io.BufferedInputStream
import java.io.File

 data class ShellResult(val code: Int, val out: String, val err: String, val truncated: Boolean, val launchProcess: String = "", val launchUid: Int = -1, val executionDurationNs: Long? = null, val executionUid: Int = -1)
class ShellExecutor(private val shell: String = "/system/bin/sh") {
    fun execute(source: String, root: Boolean, token: RunToken): ShellResult {
        token.check()
        // Each request owns a fresh shell. Never reuse a session across rule executions.
        val bin = if (shell.startsWith("/system/")) "/system/bin/" else "/usr/bin/"
        val command = listOf(bin + "setsid", shell, "-c", "printf '%s\\n' \"\$\$\"; exec \"\$1\" -c \"\$2\"", "hukori", shell, source)
        fun quote(value: String) = "'" + value.replace("'", "'\"'\"'") + "'"
        val argv = if (root) listOf("su", "-c", command.joinToString(" ", transform = ::quote)) else command
        val began = System.nanoTime()
        val process = ProcessBuilder(argv).start()
        process.outputStream.close()
        val truncated = AtomicBoolean(false)
        val group = AtomicInteger(0)
        val groupStart = java.util.concurrent.atomic.AtomicReference("")
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        fun reader(input: InputStream, output: ByteArrayOutputStream, handshake: Boolean = false) = Thread({
            try {
                BufferedInputStream(input).use {
                    if (handshake) {
                        val header = StringBuilder()
                        while (header.length < 16) { val ch = it.read(); if (ch < 0 || ch == 10) break; header.append(ch.toChar()) }
                        val pid = header.toString().toIntOrNull() ?: 0
                        if (pid > 1) { groupStart.set(runCatching { File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[19] }.getOrDefault("")); group.set(pid) }
                    }
                    val buffer = ByteArray(2048)
                    while (true) {
                        val size = it.read(buffer); if (size < 0) break
                        synchronized(output) {
                            val available = (32768 - output.size()).coerceAtLeast(0)
                            output.write(buffer, 0, minOf(size, available))
                            if (available < size) truncated.set(true)
                        }
                    }
                }
            } catch (_: java.io.IOException) { /* Pipe closes on cancellation. */ }
        }, "hukori-shell-reader").apply { isDaemon = true; start() }
        val outReader = reader(process.inputStream, stdout, true)
        val errReader = reader(process.errorStream, stderr)
        try {
            token.interruptibleWait {
                val remaining = token.remainingWaitNanos()
                if(remaining == Long.MAX_VALUE) process.waitFor()
                else if(!process.waitFor(remaining, TimeUnit.NANOSECONDS)) throw DeadlineExceeded()
            }
            token.check()
            outReader.join(200); errReader.join(200)
            check(!outReader.isAlive && !errReader.isAlive) { "子进程仍持有输出管道，任务清理未完成" }
            return ShellResult(process.exitValue(), synchronized(stdout) { stdout.toString("UTF-8") },
                synchronized(stderr) { stderr.toString("UTF-8") }, truncated.get(), executionDurationNs = (System.nanoTime() - began).coerceAtLeast(0))
        } finally {
            val interrupted = Thread.interrupted()
            // Only signal a group whose original leader is still alive with the recorded start time.
            // If that identity is gone, report pipe cleanup failure rather than signal a recycled PID.
            val pid = group.get()
            val stillOwned = pid > 1 && groupStart.get().isNotBlank() && runCatching {
                File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[19] == groupStart.get()
            }.getOrDefault(false)
            if (stillOwned) {
                val kill = listOf(bin + "kill", "-KILL", "--", "-$pid")
                runCatching {
                    val killer = ProcessBuilder(if (root) listOf("su", "-c", kill.joinToString(" ", transform = ::quote)) else kill).start()
                    if (!killer.waitFor(200, TimeUnit.MILLISECONDS)) killer.destroyForcibly()
                    killer.inputStream.close(); killer.errorStream.close(); killer.outputStream.close()
                }
            }
            process.destroy()
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.inputStream.close() }; runCatching { process.errorStream.close() }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
