package com.hewei.hukori.hook

import android.content.Context
import android.os.Build
import com.hewei.hukori.discovery.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.BoundedEventWorker
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong

/** OBSERVE only. No ReaderMode, NDEF access, transceive, policy changes or periodic work. */
internal class NfcEventSource(private val context:Context,private val loader:ClassLoader,
    private val install:(Executable,String,SystemEventSources.Observer)->AutoCloseable,
    private val emit:(TriggerEvent,Long)->Unit,private val problem:(String?)->Unit):AutoCloseable {
    private data class Interest(val user:Int,val revision:Long)
    private data class Raw(val uid:ByteArray,val interest:Interest,val captured:Long)
    @Volatile private var interest=Interest(-1,0)
    @Volatile private var closed=false
    private val resources=SourceResources()
    private val session=java.util.UUID.randomUUID().toString();private val sequence=AtomicLong()
    private val worker=BoundedEventWorker<Raw>("hukori-nfc-events",256,256*256L,{raw->
        if(!closed && raw.interest===interest) {
            val digits="0123456789ABCDEF"
            val hex=CharArray(raw.uid.size*2).also { chars -> raw.uid.forEachIndexed { i,b -> val n=b.toInt() and 255;chars[i*2]=digits[n ushr 4];chars[i*2+1]=digits[n and 15] } }.concatToString()
            emit(TriggerEvent(id="$session:${sequence.incrementAndGet()}",provider=NfcTriggers.ID,userId=raw.interest.user,
                capturedNanos=raw.captured,values=mapOf("uid" to JsonPrimitive(hex))),raw.interest.revision)
        }
    },{problem("NFC 事件处理失败：${it.javaClass.simpleName}")})
    fun ready()=!closed && resources.handles.isNotEmpty()
    fun update(user:Int,revision:Long){check(!closed);interest=Interest(user,revision)}
    fun start() {
        check(!closed && resources.handles.isEmpty())
        check(context.packageName==NfcTriggers.PACKAGE && context.classLoader===loader){"nfc_loader_identity"}
        val paths=SystemSourceMethods.loadedPaths(loader).map(::File)
        val loaded=paths.map{it.canonicalPath}.toSet()
        check((listOf(context.applicationInfo.sourceDir)+context.applicationInfo.splitSourceDirs.orEmpty()).all{File(it).canonicalPath in loaded}){"nfc_installed_input_mismatch"}
        val canonical=SystemMethodQuery("nfc.discovery/1","com.android.nfc.NfcService","onRemoteEndpointDiscovered","void",listOf(listOf("com.android.nfc.DeviceHost\$TagEndpoint")))
        val inline=SystemMethodQuery("nfc.discovery.inline/1","com.android.nfc.dhimpl.NativeNfcManager","notifyNdefMessageListeners","void",listOf(listOf("com.android.nfc.dhimpl.NativeNfcTag")),
            strings=listOf("onRemoteEndpointDiscovered"),invokes=listOf(SystemMethodDescriptor("com.android.nfc.NfcService","sendMessage",listOf("int","java.lang.Object"),"void")))
        val uid=SystemMethodQuery("nfc.uid/1","com.android.nfc.dhimpl.NativeNfcTag","getUid","byte[]",listOf(emptyList()))
        val methods=HashMap<SystemMethodDescriptor,Method>()
        val results=SystemDexResolver(File(context.codeCacheDir,"hukori-nfc-dex")).prepareClasspath(paths,Build.FINGERPRINT.orEmpty().ifBlank{"unknown-build"}) { preparation ->
            preparation.locateAll(listOf(canonical,inline,uid)) { match -> methods[match.descriptor]=match.descriptor.resolve(loader,loader) }
        }
        val first=results.getValue(canonical)
        if(first.isFailure && first.exceptionOrNull() !is SystemMethodNotFoundException)throw requireNotNull(first.exceptionOrNull())
        val target=methods.getValue((if(first.isSuccess)first else results.getValue(inline)).getOrThrow().descriptor)
        val getUid=methods.getValue(results.getValue(uid).getOrThrow().descriptor)
        resources.handles+=install(target,"nfc:discovery",resources.observer(object:SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any?=interest.takeIf{it.user>=0}
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val stamp=state as? Interest ?: return
                if(error!=null || closed || stamp!==interest)return
                val tag=args.firstOrNull()?.takeIf{getUid.declaringClass.isInstance(it)} ?: return
                val bytes=getUid.invoke(tag) as? ByteArray ?: return
                if(bytes.isEmpty() || bytes.size>64)return
                if(!worker.offer(Raw(bytes.copyOf(),stamp,System.nanoTime()),bytes.size+64L))problem("NFC 事件队列已满")
            }
        }))
        problem(null)
    }
    fun idle()=worker.idle()
    override fun close() {
        closed=true
        // Failed unhooks remain owned by SourceResources; the caller retains this source.
        var failure:Throwable?=null
        try{resources.close()}catch(t:Throwable){failure=t}
        worker.close()
        if(!worker.awaitClosed(2000)){val t=IllegalStateException("nfc_worker_busy");if(failure==null)failure=t else failure.addSuppressed(t)}
        failure?.let{throw it}
    }
}
