package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class WallpaperRuntimeTest {
    @Test fun networkOriginalAssetAndTypedScreenshotInputsReachThePortUnchanged() = runBlocking {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            val received=mutableListOf<WallpaperSpec>();var callback:((Result<Map<String,Any?>>)->Unit)?=null
            val cancelled=AtomicInteger();val handlers=CapabilityHandlers()
            WallpaperRuntime.register(handlers,host,WallpaperPort { spec,_,done -> received+=spec;callback=done;AutoCloseable { cancelled.incrementAndGet() } })
            val sources=listOf("https://example.test/image.jpg", "hukori-image:"+"a".repeat(64), mapOf("imageUri" to "content://test/screenshot"))
            for(source in sources) {
                val node=WallpaperAction.withSpec(ScriptNode(provider=WallpaperAction.PROVIDER),WallpaperSpec("{image}",WallpaperTarget.LOCK))
                val prepared=handlers.prepare(node)!!
                prepared.use {
                    val pending=prepared.execute(mapOf("image" to source),RunToken().apply { executionScope=0 }) as PendingAction
                    assertFalse(pending.future.isDone)
                    val output=mapOf<String,Any?>("wallpaperId" to 7,"target" to "LOCK","stage" to "COMPLETED")
                    callback!!(Result.success(output));callback!!(Result.failure(IllegalStateException("late callback")))
                    assertEquals(output,pending.await())
                }
            }
            assertEquals(sources.take(2)+"content://test/screenshot",received.map { it.image })
            assertTrue(received.all { it.target==WallpaperTarget.LOCK });assertEquals(0,cancelled.get())
        }
    }
    @Test fun cancelledPendingWallpaperReleasesItsOperationExactlyOnce() = runBlocking {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            val cancelled=AtomicInteger();lateinit var callback:(Result<Map<String,Any?>>)->Unit
            val handlers=CapabilityHandlers()
            WallpaperRuntime.register(handlers,host,WallpaperPort { _,_,done -> callback=done;AutoCloseable { cancelled.incrementAndGet() } })
            val node=WallpaperAction.withSpec(ScriptNode(provider=WallpaperAction.PROVIDER),WallpaperSpec("/tmp/hukori-owned.png"))
            handlers.prepare(node)!!.use { prepared ->
                val pending=prepared.execute(emptyMap(),RunToken().apply { executionScope=0 }) as PendingAction
                val job=launch(start=CoroutineStart.UNDISPATCHED) { pending.await();fail("cancelled action continued") }
                job.cancelAndJoin();job.cancel();assertEquals(1,cancelled.get())
                callback(Result.success(mapOf("wallpaperId" to 8)))
                assertTrue(job.isCancelled)
            }
        }
    }
}
