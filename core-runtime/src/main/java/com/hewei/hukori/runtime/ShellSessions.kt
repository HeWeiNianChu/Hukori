package com.hewei.hukori.runtime

import java.io.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** Persistent SU sessions: serialized per argv, explicit owner, separate stream completion. */
class ShellSessions : AutoCloseable {
    private val sessions = LinkedHashMap<List<String>, CompletableFuture<Session>>()
    private var closed = false
    private val failedCleanup = ConcurrentHashMap<Session,Throwable>()
    fun execute(command: String, su: String, singleShot: Boolean, token: RunToken): ShellResult {
        token.check()
        check(failedCleanup.isEmpty()) { "先前 Shell 会话清理未完成" }
        val argv = parseArgv(su)
        var reservation:CompletableFuture<Session>?=null
        val session = if(singleShot) {
            synchronized(sessions) { check(!closed) { "Shell 执行器已关闭" } }
            Session(argv)
        } else {
            var create=false
            var stale:Session?=null
            val future=synchronized(sessions) {
                check(!closed) { "Shell 执行器已关闭" }
                sessions[argv]?.getNow(null)?.takeIf { it.closed }?.let { stale=it;sessions.remove(argv) }
                sessions[argv] ?: run {
                    check(sessions.size<8) { "共享 Shell 会话数量已达上限" }
                    CompletableFuture<Session>().also { sessions[argv]=it;create=true }
                }
            }
            reservation=future
            stale?.let { retire(it) }
            if(create) {
                try { future.complete(Session(argv)) }
                catch(t:Throwable) { future.completeExceptionally(t);synchronized(sessions) { sessions.remove(argv,future) } }
            }
            try { token.awaitCompletion(future) }
            catch(e:ExecutionException) { throw (e.cause ?: e) }
        }
        try { return session.execute(command, token) }
        finally {
            if(singleShot || session.closed) {
                synchronized(sessions) { if(reservation!=null)sessions.remove(argv,reservation) }
                try { session.close() }
                catch(t:Throwable) { failedCleanup[session]=t;throw t }
            }
        }
    }
    override fun close() {
        val owned=synchronized(sessions) { closed=true;sessions.values.toList().also { sessions.clear() } }
        // Explicit teardown can retry previously failed cleanup, never periodically.
        failedCleanup.keys.toList().forEach(::retire)
        // A late initializer transfers ownership to teardown; never close under the pool lock.
        owned.forEach { future -> future.whenComplete { session,_ -> session?.let { retire(it) } } }
        failedCleanup.values.firstOrNull()?.let { throw IllegalStateException("Shell 清理未完成",it) }
    }
    private fun retire(session:Session) {
        try { session.close();failedCleanup.remove(session) }
        catch(t:Throwable) { failedCleanup[session]=t }
    }
    fun cleanupFailures():List<Throwable> = failedCleanup.values.toList()
    private class Frame(val marker: String) {
        fun eof(stderr: Boolean) { if ((if(stderr) errorDone else outputDone).compareAndSet(false, true)) done.countDown() }
        val out = StringBuilder(); val err = StringBuilder(); val done = CountDownLatch(2)
        val outputDone = AtomicBoolean(); val errorDone = AtomicBoolean()
        @Volatile var code: Int? = null
        @Volatile var truncated = false
        fun line(text: String, stderr: Boolean, newline: Boolean = true) {
            if (text.startsWith(marker)) {
                val suffix = text.removePrefix(marker)
                if (stderr && suffix == "ERR" && errorDone.compareAndSet(false, true)) { done.countDown(); return }
                if (!stderr && suffix.startsWith("OUT:")) {
                    val status = suffix.removePrefix("OUT:").toIntOrNull()
                    if (status != null && outputDone.compareAndSet(false, true)) { code = status; done.countDown(); return }
                }
            }
            val target = if(stderr) err else out
            synchronized(target) {
                val room = 65536 - target.length
                if(room > 0) target.append((text + if(newline) "\n" else "").take(room))
                if(text.length + 1 > room) truncated = true
            }
        }
    }
    private class Session(argv: List<String>) : AutoCloseable {
        private val process = ProcessBuilder(argv).start()
        private val writer = process.outputStream.bufferedWriter()
        private val lock = java.util.concurrent.locks.ReentrantLock()
        @Volatile var closed = false
        @Volatile private var current: Frame? = null
        private val identityMarker = "HUKORI_UID_${UUID.randomUUID().toString().replace("-", "")}:"
        private val identityReady = CountDownLatch(1)
        @Volatile private var executionUid = -1
        private fun receive(text: String, stderr: Boolean) {
            if (!stderr && text.startsWith(identityMarker)) {
                executionUid = text.removePrefix(identityMarker).toIntOrNull() ?: -1
                identityReady.countDown()
            } else current?.line(text, stderr)
        }
        private fun reader(stream: InputStream, stderr: Boolean) = Thread({
            try {
                stream.reader(Charsets.UTF_8).use { input ->
                    val line = StringBuilder()
                    while (true) {
                        val ch = input.read(); if (ch < 0) break
                        if (ch == 10) { receive(line.toString(), stderr); line.setLength(0) }
                        else if (line.length < 65536) line.append(ch.toChar()) else current?.truncated = true
                    }
                    if(line.isNotEmpty()) current?.line(line.toString(), stderr, false)
                }
            } catch (_: IOException) { }
            finally { closed = true; identityReady.countDown(); current?.eof(stderr) }
        }, "hukori-shell-stream").apply { isDaemon = true; start() }
        private val outReader = reader(process.inputStream, false)
        private val errReader = reader(process.errorStream, true)
        init {
            val id = if (File("/system/bin/id").canExecute()) "/system/bin/id" else "/usr/bin/id"
            try { writer.write("printf '$identityMarker'; $id -u\n");writer.flush() }
            catch(t:Throwable) { runCatching { close() }.onFailure(t::addSuppressed);throw t }
        }
        fun execute(source: String, token: RunToken): ShellResult {
            token.interruptibleWait {
                if(!lock.tryLock(token.remainingWaitNanos(), TimeUnit.NANOSECONDS)) throw DeadlineExceeded()
            }
            try {
                token.check(); check(!closed && process.isAlive) { "Shell 会话已退出" }
                token.interruptibleWait {
                    if(!identityReady.await(token.remainingWaitNanos(), TimeUnit.NANOSECONDS)) throw DeadlineExceeded()
                }
                token.check(); check(!closed) { "Shell 会话已退出" }
                val began = System.nanoTime()
                val frame = Frame("HUKORI_${UUID.randomUUID().toString().replace("-", "")}_")
                current = frame
                // eval preserves cwd/exports in the session; capture $? before printing completion.
                val quoted = "'" + source.replace("'", "'\"'\"'") + "'"
                val status = "hukori_status_" + UUID.randomUUID().toString().replace("-", "")
                writer.write("eval $quoted\n$status=\$?\nprintf '\\n${frame.marker}OUT:%s\\n' \"\$$status\"\nprintf '\\n${frame.marker}ERR\\n' >&2\nunset $status\n")
                writer.flush()
                try {
                    token.interruptibleWait {
                        if(!frame.done.await(token.remainingWaitNanos(), TimeUnit.NANOSECONDS)) throw DeadlineExceeded()
                    }
                    token.check()
                }
                catch(e: Throwable) { close(); throw e }
                val code = frame.code ?: if(process.waitFor(200, TimeUnit.MILLISECONDS)) process.exitValue() else error("Shell 会话在完成标记前退出")
                fun output(value: StringBuilder) = synchronized(value) {
                    // Remove the one framing newline, retaining a command's own trailing newline.
                    if(frame.code != null) value.toString().removeSuffix("\n") else value.toString()
                }
                return ShellResult(code, output(frame.out), output(frame.err), frame.truncated, executionDurationNs = (System.nanoTime() - began).coerceAtLeast(0), executionUid = executionUid)
            } finally { current = null; lock.unlock() }
        }
        override fun close() {
            closed = true
            process.destroy()
            if(process.isAlive) process.destroyForcibly()
            runCatching { writer.close() }
            runCatching { process.inputStream.close() }; runCatching { process.errorStream.close() }
            listOf(outReader,errReader).filter{it!==Thread.currentThread()}.forEach { it.join(1000) }
            check(!outReader.isAlive&&!errReader.isAlive){"shell_reader_still_running"}
        }
    }
    companion object {
        fun parseArgv(text: String): List<String> {
            val result = ArrayList<String>(); val part = StringBuilder(); var quote: Char? = null; var escape = false; var started = false
            text.forEach { ch ->
                when {
                    escape -> { part.append(ch); escape = false; started = true }
                    ch == '\\' && quote != '\'' -> escape = true
                    quote != null -> if(ch == quote) quote = null else part.append(ch)
                    ch == '\'' || ch == '"' -> { quote = ch; started = true }
                    ch.isWhitespace() -> if(started) { result.add(part.toString()); part.setLength(0); started = false }
                    else -> { part.append(ch); started = true }
                }
            }
            require(quote == null && !escape) { "SU 命令引号未闭合" }
            if(started) result.add(part.toString())
            require(result.isNotEmpty()) { "SU 命令为空" }
            return result
        }
    }
}
