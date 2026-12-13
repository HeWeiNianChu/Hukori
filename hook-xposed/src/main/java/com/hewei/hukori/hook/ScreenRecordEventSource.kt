package com.hewei.hukori.hook

import android.content.Context
import android.net.Uri
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.lang.reflect.Executable

/** The recorder's successful save return owns the proof, never a filename or MediaStore guess. */
internal class ScreenRecordEventSource(context:Context,loader:ClassLoader,
    install:(Executable,String,SystemEventSources.Observer)->AutoCloseable,emit:(TriggerEvent,Long)->Unit,
    problem:(String,String?)->Unit):FileMediaPeerSource(context,loader,install,emit,problem) {
    override fun prepare(methods:FileMediaSourceMethods):List<Hook> {
        if(context.packageName!="com.android.systemui") {
            val proof=VendorScreenRecordProof({scope},{token,uri->
                val captured=token as Scope
                publish(captured,TriggerEvent(provider=FileMediaTriggers.SCREEN_RECORD,userId=android.os.Process.myUid()/100000,values=mapOf(
                    "uri" to JsonPrimitive(uri.toString()),"path" to JsonNull,"fileName" to JsonNull,"mimeType" to JsonPrimitive("video/mp4"),"packageName" to JsonPrimitive(context.packageName))))
            })
            return proof.prepare(methods,context.packageName).map { Hook(it.method,it.id,it.observer) }
        }
        val recorder=methods.type("com.android.systemui.screenrecord.ScreenMediaRecorder") ?: error("系统录屏保存链尚未匹配：${context.packageName}")
        val saved=requireNotNull(methods.type("com.android.systemui.screenrecord.ScreenMediaRecorder\$SavedRecording"))
        val save=recorder.declaredMethods.single { it.name=="save" && it.returnType==saved &&
            (it.parameterCount==0 || it.parameterTypes.contentEquals(arrayOf(Uri::class.java))) }
        val uriGetter=saved.declaredMethods.singleOrNull { it.name=="getUri" && it.parameterCount==0 && it.returnType==Uri::class.java }?.apply { isAccessible=true }
        val uriField=if(uriGetter==null)methods.field(saved,"mUri",Uri::class.java)else null
        val recorderContext=methods.field(recorder,"mContext",Context::class.java)
        val getUserId=Context::class.java.getDeclaredMethod("getUserId").apply { isAccessible=true }
        val user=recorder.declaredFields.singleOrNull { it.name=="mUser" && it.type==Integer.TYPE }?.apply { isAccessible=true }
        return listOf(Hook(methods.exact(save,"screenrecord.save"),"screenrecord.save",object:SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any?=scope?.let { it to (user?.getInt(receiver) ?: getUserId.invoke(recorderContext.get(receiver)) as Int) }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                @Suppress("UNCHECKED_CAST") val captured=state as? Pair<Scope,Int> ?: return
                if(error!=null||result==null)return
                val uri=(uriGetter?.invoke(result) ?: uriField?.get(result)) as? Uri ?: return
                if(uri.scheme!="content"||uri.toString().length>4096)return
                publish(captured.first,TriggerEvent(provider=FileMediaTriggers.SCREEN_RECORD,userId=captured.second,values=mapOf(
                    "uri" to JsonPrimitive(uri.toString()),"path" to JsonNull,"fileName" to JsonNull,"mimeType" to JsonPrimitive("video/mp4"),"packageName" to JsonPrimitive(context.packageName))))
            }
        }))
    }
}
