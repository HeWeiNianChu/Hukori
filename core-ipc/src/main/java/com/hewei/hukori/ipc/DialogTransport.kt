package com.hewei.hukori.ipc

import android.os.ParcelFileDescriptor
import com.hewei.hukori.model.DialogCapabilities
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor

/** Read-only pipe payloads avoid Binder's transaction size limit. Both ends have a byte limit. */
object DialogTransport {
    fun send(text: String, io: Executor, deliver: (ParcelFileDescriptor) -> Unit) {
        val bytes=text.toByteArray(Charsets.UTF_8);require(bytes.size <= DialogCapabilities.MAX_BYTES) { "对话框传输数据过大" }
        val pipe=ParcelFileDescriptor.createPipe()
        try {
            io.execute { runCatching { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) } } }
            deliver(pipe[0])
        } catch(t:Throwable) { runCatching { pipe[1].close() };throw t }
        finally { pipe[0].close() }
    }
    fun read(fd: ParcelFileDescriptor): String = ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
        val out=ByteArrayOutputStream();val buffer=ByteArray(8192)
        while(true) { val size=input.read(buffer);if(size<0)break;require(out.size()+size<=DialogCapabilities.MAX_BYTES) { "对话框传输数据过大" };out.write(buffer,0,size) }
        out.toString("UTF-8")
    }
}
