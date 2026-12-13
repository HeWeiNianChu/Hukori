package com.hewei.hukori.hook

import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import com.hewei.hukori.discovery.SystemMethodQuery
import java.lang.reflect.Method

/** Recorder scope plus actual successful MediaStore publication. No filenames or notifications as proof. */
internal class VendorScreenRecordProof(private val capture:()->Any?,private val saved:(Any,Uri)->Unit) {
    private class Frame(val token:Any?,val previous:Frame?,var uri:Uri?=null)
    private val active=ThreadLocal<Frame>()
    data class Entry(val method:Method,val id:String,val observer:SystemEventSources.Observer)
    fun prepare(methods:FileMediaSourceMethods,packageName:String):List<Entry> {
        data class Candidate(val owner:String,val method:String,val result:String,val args:List<String>,val anchor:String,val enabled:(Array<Any?>)->Boolean={true})
        val candidates=when(packageName) {
            "com.oplus.screenrecorder" -> listOf(
                Candidate("q4.h","G","void",emptyList(),"saveRecordFile"),
                Candidate("g7.g","r","boolean",listOf("long","java.lang.String","long"),"renameFile"))
            "com.miui.screenrecorder" -> listOf(
                Candidate("t0.e","P","void",listOf("boolean"),"send result to outside, record success oldPath = ",{it[0]==true}),
                Candidate("t0.h","u0","void",listOf("boolean"),"send result to outside, record success oldPath = ",{it[0]==true}))
            else -> emptyList()
        }
        val entries=ArrayList<Entry>()
        candidates.filter { methods.type(it.owner)!=null }.forEach { c ->
            val method=methods.method(SystemMethodQuery("record.vendor.${c.owner}",c.owner,c.method,c.result,listOf(c.args),strings=listOf(c.anchor)))
            entries+=Entry(method,"record.vendor.${c.owner}",object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any? {
                    if(!c.enabled(args))return null
                    return Frame(capture(),active.get()).also(active::set)
                }
                private fun restore(frame:Frame){if(frame.previous==null)active.remove()else active.set(frame.previous)}
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    val frame=state as? Frame ?: return;restore(frame)
                    if(error!=null||c.result=="boolean"&&result!=true)return
                    val uri=frame.uri ?: return
                    if(frame.previous!=null)frame.previous.uri=uri else frame.token?.let { saved(it,uri) }
                }
                override fun cancelled(state:Any?){(state as? Frame)?.let(::restore)}
            })
        }
        check(entries.isNotEmpty()){ "厂商系统录屏保存布局尚未匹配" }
        // Stable public framework APIs; the actual installed recorder scope makes these callbacks cheap.
        for(type in listOf(ContentResolver::class.java,ContentProviderClient::class.java)) {
            val method=type.getDeclaredMethod("update",Uri::class.java,ContentValues::class.java,String::class.java,Array<String>::class.java)
            check(method.returnType==Integer.TYPE)
            entries+=Entry(method,"record.publication.${type.simpleName}",object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any? {
                    val frame=active.get() ?: return null
                    val uri=args[0] as? Uri ?: return null
                    if(uri.authority?.substringAfter('@')!="media" || uri.scheme!="content")return null
                    val values=args[1] as? ContentValues ?: return null
                    if(values.getAsInteger("is_pending")!=0)return null
                    return frame to uri
                }
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    @Suppress("UNCHECKED_CAST") val proof=state as? Pair<Frame,Uri> ?: return
                    if(error==null&&(result as? Int ?: 0)>0)proof.first.uri=proof.second
                }
            })
        }
        return entries
    }
}
