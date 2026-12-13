package com.hewei.hukori.runtime

import android.os.Binder
import android.os.Process
import com.hewei.hukori.ipc.IHukoriShell
import com.hewei.hukori.model.*
import java.util.UUID
import java.util.concurrent.*

class ShellRpcEndpoint(private val enforceCaller: () -> Unit, private val defaultTimeoutMs: Long,
    private val generationGate:com.hewei.hukori.ipc.GenerationGate=com.hewei.hukori.ipc.GenerationGate()) : IHukoriShell.Stub(), AutoCloseable {
    private val launchProcess = java.io.File("/proc/self/cmdline").readText().substringBefore('\u0000')
    private val sessions = ShellSessions()
    private val workers = ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32), ThreadFactory { r -> Thread(r, "hukori-app-shell").apply { isDaemon = true } })
    private val tokens = ConcurrentHashMap<String, RunToken>()
    private val replies = ConcurrentHashMap<String, ShellReply>()
    private val completedAt = ConcurrentHashMap<String, Long>()
    private val gate = Any()
    @Volatile private var closed=false
    fun isIdleForReload():Boolean=synchronized(gate){tokens.isEmpty()&&replies.isEmpty()}
    private val collector = Executors.newSingleThreadScheduledExecutor { r -> Thread(r,"hukori-shell-cleanup").apply { isDaemon=true } }
    init { collector.scheduleWithFixedDelay({
        val now=android.os.SystemClock.elapsedRealtime()
        completedAt.entries.filter { now-it.value>120000 }.forEach { entry -> replies.remove(entry.key);completedAt.remove(entry.key) }
    },30,30,TimeUnit.SECONDS) }
    private fun checkCaller() = enforceCaller()
        override fun start(command: String, suCommand: String, singleShot: Boolean, timeoutMs: Long): String = generationGate.withLease {
            checkCaller(); require(command.length <= 32768 && suCommand.length <= 1024)
            require(timeoutMs == 0L || timeoutMs in 50..3600000)
            val id = UUID.randomUUID().toString(); val token = RunToken()
            val deadline = if(timeoutMs > 0) timeoutMs else defaultTimeoutMs
            token.deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadline)
            synchronized(gate) {
                check(!closed){"shell_endpoint_closed"}
                check(tokens.size + replies.size < 64) { "Shell 请求过多" }
                tokens[id] = token
            }
            try { workers.execute {
                try { val r = sessions.execute(command, suCommand, singleShot, token); replies[id] = ShellReply(true, r.code, r.out, r.err, r.truncated, launchProcess=launchProcess, launchUid=Process.myUid(), executionDurationNs=r.executionDurationNs, executionUid=r.executionUid) }
                catch(e: Throwable) { replies[id] = ShellReply(done = true, error = e.message ?: e.javaClass.name, failure = when(e) { is DeadlineExceeded -> RunStatus.TIMED_OUT; is java.util.concurrent.CancellationException, is InterruptedException -> RunStatus.CANCELLED; else -> RunStatus.FAILED }) }
                finally { tokens.remove(id); completedAt[id]=android.os.SystemClock.elapsedRealtime() }
            } } catch(e: Throwable) { tokens.remove(id); throw e }
            id
        }
        override fun poll(requestId: String): String = generationGate.withLease {
            checkCaller()
            val reply=replies.remove(requestId)
            if(reply != null) completedAt.remove(requestId)
            Wire.json.encodeToString(reply ?: if(tokens.containsKey(requestId)) ShellReply() else ShellReply(done = true, error = "Shell 请求不存在"))
        }
        override fun cancel(requestId: String) { generationGate.withLease { checkCaller(); tokens[requestId]?.cancelled = true; replies.remove(requestId) } }
    override fun close() { generationGate.pause(); synchronized(gate){closed=true};tokens.values.forEach { it.cancelled = true }; sessions.close(); workers.shutdownNow(); collector.shutdownNow() }
    fun awaitClosed(timeoutMs:Long):Boolean=workers.awaitTermination(timeoutMs,TimeUnit.MILLISECONDS)&&collector.awaitTermination(timeoutMs,TimeUnit.MILLISECONDS)
}
