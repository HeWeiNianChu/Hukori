package com.hewei.hukori.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import com.hewei.hukori.ipc.IHukoriWallpaperImageResult
import com.hewei.hukori.model.WallpaperAction
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.FileSystems
import java.nio.file.StandardWatchEventKinds
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Android decode/EXIF/FD pipeline in an owned host JVM, with native graphics; no emulator. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WallpaperImagesTest {
    private val context get()=RuntimeEnvironment.getApplication()
    private fun image(width:Int,height:Int,jpeg:Boolean=false,paint:(Bitmap)->Unit):File {
        val bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        val file=File.createTempFile("hukori-wallpaper-test-",if(jpeg)".jpg" else ".png",context.cacheDir)
        try { paint(bitmap);file.outputStream().use { assertTrue(bitmap.compress(if(jpeg)Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG,100,it)) } }
        finally { bitmap.recycle() }
        return file
    }
    private fun prepared(source:String,width:Int,height:Int):ByteArray {
        val done=CompletableFuture<ByteArray>()
        WallpaperImages(context).prepare(UUID.randomUUID().toString(),source,null,width,height,object:IHukoriWallpaperImageResult.Stub() {
            override fun complete(image:ParcelFileDescriptor?,error:String) {
                if(error.isNotEmpty() || image==null)done.completeExceptionally(IllegalStateException(error))
                else try { ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(image.fileDescriptor)).use { done.complete(it.readBytes()) } }
                catch(t:Throwable) { done.completeExceptionally(t) }
            }
        })
        return done.get(10,TimeUnit.SECONDS)
    }
    @Test fun centeredFillKeepsAspectRatioAndReturnsAReadablePreparedFile() {
        val file=image(120,60) { bitmap ->
            for(y in 0 until 60)for(x in 0 until 120)bitmap.setPixel(x,y,when { x<30->Color.RED;x<90->Color.GREEN;else->Color.BLUE })
        }
        try {
            val bytes=prepared(file.absolutePath,60,60)
            val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size)
            try {
                assertEquals(60,bitmap.width);assertEquals(60,bitmap.height)
                assertEquals(Color.GREEN,bitmap.getPixel(5,30));assertEquals(Color.GREEN,bitmap.getPixel(54,30))
            } finally { bitmap.recycle() }
        } finally { file.delete() }
    }
    @Test fun exifRotationIsAppliedBeforeAspectFilling() {
        val file=image(40,20,true) { bitmap ->
            for(y in 0 until 20)for(x in 0 until 40)bitmap.setPixel(x,y,if(x<20)Color.RED else Color.BLUE)
        }
        try {
            ExifInterface(file.absolutePath).apply { setAttribute(ExifInterface.TAG_ORIENTATION,ExifInterface.ORIENTATION_ROTATE_90.toString());saveAttributes() }
            val bytes=prepared(file.absolutePath,20,40);val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size)
            try {
                val top=bitmap.getPixel(10,5);val bottom=bitmap.getPixel(10,34)
                assertTrue(Color.red(top)>220 && Color.blue(top)<35)
                assertTrue(Color.blue(bottom)>220 && Color.red(bottom)<35)
            } finally { bitmap.recycle() }
        } finally { file.delete() }
    }
    @Test fun httpRedirectUsesTheSameValidatedDecodePipeline() {
        val file=image(24,24) { it.eraseColor(Color.CYAN) };val bytes=file.readBytes();val calls=AtomicInteger()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/redirect") { exchange -> calls.incrementAndGet();exchange.responseHeaders.add("Location","/image");exchange.sendResponseHeaders(302,-1);exchange.close() }
        server.createContext("/image") { exchange -> calls.incrementAndGet();exchange.sendResponseHeaders(200,bytes.size.toLong());exchange.responseBody.use { it.write(bytes) } }
        server.start()
        try {
            val result=prepared("http://127.0.0.1:${server.address.port}/redirect",24,24)
            val bitmap=BitmapFactory.decodeByteArray(result,0,result.size)
            try { assertEquals(Color.CYAN,bitmap.getPixel(12,12));assertEquals(2,calls.get()) } finally { bitmap.recycle() }
        } finally { server.stop(0);file.delete() }
    }
    @Test fun oversizedOutputIsRejectedBeforeStartingAnyRequest() {
        val callbacks=AtomicInteger()
        assertThrows(IllegalArgumentException::class.java) {
            WallpaperImages(context).prepare("oversized","/unused",null,WallpaperAction.MAX_SIDE,WallpaperAction.MAX_SIDE,
                object:IHukoriWallpaperImageResult.Stub() { override fun complete(image:ParcelFileDescriptor?,error:String) { callbacks.incrementAndGet();image?.close() } })
        }
        assertEquals(0,callbacks.get())
    }
    @Test fun cancellingAnActiveDownloadReportsOnceAndDeletesItsOwnedTemporaryFile() {
        val file=image(24,24) { it.eraseColor(Color.MAGENTA) };val bytes=file.readBytes()
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val serverDone=CountDownLatch(1)
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/held") { exchange ->
            try {
                exchange.sendResponseHeaders(200,bytes.size.toLong())
                exchange.responseBody.use { body ->
                    body.write(bytes,0,1);body.flush();entered.countDown()
                    if(release.await(10,TimeUnit.SECONDS))body.write(bytes,1,bytes.size-1)
                }
            } catch(_:java.io.IOException) { /* Expected if cancellation closed the transport. */ }
            finally { exchange.close();serverDone.countDown() }
        }
        val endpoint=WallpaperImages(context);val id=UUID.randomUUID().toString()
        val directory=File(context.cacheDir,"wallpaper-work")
        val done=CompletableFuture<String>();val callbacks=AtomicInteger();val images=AtomicInteger()
        server.start()
        try { FileSystems.getDefault().newWatchService().use { events ->
            directory.toPath().register(events,StandardWatchEventKinds.ENTRY_DELETE)
            endpoint.prepare(id,"http://127.0.0.1:${server.address.port}/held",null,24,24,
                object:IHukoriWallpaperImageResult.Stub() { override fun complete(image:ParcelFileDescriptor?,error:String) {
                    callbacks.incrementAndGet();if(image!=null)images.incrementAndGet();done.complete(error)
                } })
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            val original=directory.listFiles()!!.single { it.name.startsWith("hukori-original-") }
            endpoint.cancel(id)
            assertTrue(done.get(3,TimeUnit.SECONDS).contains("取消"))
            release.countDown();assertTrue(serverDone.await(5,TimeUnit.SECONDS))
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
            var removed=false
            while(!removed) {
                // Wait for the actual delete notification; never resample file state on a timer.
                val key=events.poll((deadline-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS)
                assertNotNull("cancelled download retained its temporary file",key)
                removed=key!!.pollEvents().any { it.context().toString()==original.name };key.reset()
            }
            assertFalse(original.exists());assertEquals(1,callbacks.get());assertEquals(0,images.get())
        } } finally { release.countDown();endpoint.cancel(id);server.stop(0);file.delete() }
    }
}
