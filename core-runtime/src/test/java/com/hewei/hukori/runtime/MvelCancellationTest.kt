package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class MvelCancellationTest {
    class Blocker {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        fun value():Int { entered.countDown();check(release.await(3,TimeUnit.SECONDS));return 42 }
    }
    @Test fun cancellationDoesNotWaitForAnotherCallsMutableAst() {
        val blocker=Blocker();val token=RunToken()
        val program=MvelProgram("blocker.value()",javaClass.classLoader!!,capacity=1)
        val workers=Executors.newFixedThreadPool(2)
        try {
            val first=workers.submit<Any?> { program.execute(mapOf("blocker" to blocker),RunToken()) }
            assertTrue(blocker.entered.await(2,TimeUnit.SECONDS))
            val second=workers.submit {
                assertThrows(CancellationException::class.java) { program.execute(mapOf("blocker" to blocker),token) }
            }
            token.cancelled=true;second.get(1,TimeUnit.SECONDS)
            assertFalse(first.isDone);blocker.release.countDown();assertEquals(42,first.get(2,TimeUnit.SECONDS))
        } finally { blocker.release.countDown();workers.shutdownNow();program.close() }
    }
    @Test fun sequentialWorkerMigrationReusesOneWarmedProgram() {
        MvelProgram("value + 1",javaClass.classLoader!!).use { program ->
            val workers=List(12) { Executors.newSingleThreadExecutor() }
            try {
                workers.forEachIndexed { index, worker ->
                    assertEquals(index+1,worker.submit<Any?> {
                        program.execute(mapOf("value" to index),RunToken())
                    }.get(2,TimeUnit.SECONDS))
                }
                // Allocation is the contract under test: thread migration without overlap
                // must not keep compiling and retaining additional mutable programs.
                val field=program.javaClass.getDeclaredField("expressions").apply { isAccessible=true }
                assertEquals(1,(field.get(program) as Array<*>).size)
            } finally { workers.forEach { it.shutdownNow() } }
        }
    }
    class Recursor {
        internal lateinit var program:MvelProgram
        fun next(depth:Int):Int = if(depth==0)0 else
            1+(program.execute(mapOf("recursor" to this,"depth" to depth-1),RunToken()) as Number).toInt()
    }
    @Test fun recursionBeyondRetainedCapacityNeverBorrowsAnActiveProgram() {
        val recursor=Recursor()
        MvelProgram("recursor.next(depth)",javaClass.classLoader!!,capacity=2).use { program ->
            recursor.program=program
            assertEquals(12,program.execute(mapOf("recursor" to recursor,"depth" to 12),RunToken()))
            assertEquals(3,program.execute(mapOf("recursor" to recursor,"depth" to 3),RunToken()))
        }
    }

}
