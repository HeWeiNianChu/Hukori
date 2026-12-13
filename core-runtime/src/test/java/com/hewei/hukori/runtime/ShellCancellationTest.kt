package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.*

class ShellCancellationTest {
    private fun token()=RunToken().apply { deadlineNanos=System.nanoTime()+TimeUnit.SECONDS.toNanos(5) }
    private fun failure(future:Future<*>):Throwable {
        try { future.get(3,TimeUnit.SECONDS);error("expected failure") }
        catch(e:ExecutionException) { return e.cause!! }
    }
    @Test(timeout=10000) fun queuedCancellationDoesNotKillActiveSharedSession() {
        val dir=Files.createTempDirectory("hukori-shell-cancel").toFile()
        val ready=dir.resolve("ready");val release=dir.resolve("release")
        check(ProcessBuilder("mkfifo",ready.path,release.path).start().waitFor()==0)
        val workers=Executors.newFixedThreadPool(2)
        try {
            ShellSessions().use { sessions ->
                val active=workers.submit<ShellResult> { sessions.execute("printf r > '${ready.path}'; read hukori_line < '${release.path}'; export HUKORI_ACTIVE=kept; printf done","/bin/sh",false,token()) }
                ready.inputStream().use { assertEquals('r'.code,it.read()) }
                val queuedToken=token()
                val queued=workers.submit<ShellResult> { sessions.execute("export HUKORI_ACTIVE=wrong","/bin/sh",false,queuedToken) }
                queuedToken.cancelled=true
                assertTrue(failure(queued) is CancellationException)
                release.outputStream().use { it.write("continue\n".toByteArray()) }
                assertEquals("done",active.get(3,TimeUnit.SECONDS).out)
                assertEquals("kept",sessions.execute("printf '%s' \"\$HUKORI_ACTIVE\"","/bin/sh",false,token()).out)
            }
        } finally { workers.shutdownNow();dir.deleteRecursively() }
    }
    @Test(timeout=10000) fun activeLegacyProcessCancellationWakesWithoutPeriodicChecking() {
        val dir=Files.createTempDirectory("hukori-shell-process").toFile()
        val ready=dir.resolve("ready");val block=dir.resolve("block")
        check(ProcessBuilder("mkfifo",ready.path,block.path).start().waitFor()==0)
        val worker=Executors.newSingleThreadExecutor();val token=RunToken()
        try {
            val task=worker.submit<ShellResult> { ShellExecutor("/bin/sh").execute("printf r > '${ready.path}'; read line < '${block.path}'",false,token) }
            ready.inputStream().use { assertEquals('r'.code,it.read()) }
            token.cancelled=true
            assertTrue(failure(task) is CancellationException)
            assertEquals(0,worker.submit<Int> { ShellExecutor("/bin/sh").execute("true",false,RunToken()).code }.get())
        } finally { token.cancelled=true;worker.shutdownNow();dir.deleteRecursively() }
    }
    @Test(timeout=10000) fun sessionIdentityFailureWakesOnEof() {
        ShellSessions().use { sessions ->
            val error=assertThrows(Exception::class.java) { sessions.execute("true","/bin/sh -c 'exit 3'",true,token()) }
            assertTrue(error is IllegalStateException || error is java.io.IOException)
        }
    }
}
