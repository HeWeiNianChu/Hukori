package com.hewei.hukori.hook

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import com.hewei.hukori.model.*
import com.hewei.hukori.discovery.SystemMethodQuery
import kotlinx.serialization.json.*
import java.lang.reflect.Executable

/** sendIntent is only a row snapshot point; successful provider update is the commit boundary. */
internal class DownloadEventSource(context:Context,loader:ClassLoader,
    install:(Executable,String,SystemEventSources.Observer)->AutoCloseable,emit:(TriggerEvent,Long)->Unit,
    problem:(String,String?)->Unit):FileMediaPeerSource(context,loader,install,emit,problem) {
    private data class Frame(val scope:Scope,val previous:Frame?,val status:Int?,val rowId:Long?,val qualified:Boolean,val events:MutableList<TriggerEvent> = ArrayList(),var invalid:Boolean=false)
    private val updates=ThreadLocal<Frame>()
    private val delivered=object:LinkedHashMap<String,Int>(64,.75f,true){override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Int>?)=size>4096}
    override fun reset(){synchronized(delivered){delivered.clear()}}
    override fun prepare(methods:FileMediaSourceMethods):List<Hook> {
        val provider=methods.type("com.android.providers.downloads.DownloadProvider")
            ?: error("下载提供程序提交链尚未匹配；迁类到 provider.DownloadProvider 的终态回调需要独立适配")
        val standard=methods.type("com.android.providers.downloads.DownloadInfo")
        val renamed=if(standard==null)listOf("com.android.providers.downloads.a" to "w","a.h" to "n")
            .mapNotNull { (name,method)->methods.type(name)?.let { it to method } }.singleOrNull()else null
        val info=standard ?: renamed?.first ?: error("系统下载行快照布局尚未匹配")
        val fieldNames=if(renamed==null)emptyMap()else mapOf("mId" to "a","mUid" to "B","mStatus" to "g","mDeleted" to "D",
            "mCurrentBytes" to "k","mTotalBytes" to "j","mPackage" to "i","mFileName" to "d","mMimeType" to "e","mMediaStoreUri" to "q")
        fun field(name:String,type:Class<*>) : java.lang.reflect.Field {
            val actual=fieldNames[name] ?: name
            val owner=generateSequence(info){it.superclass}.take(8).single { cls->cls.declaredFields.any { it.name==actual } }
            return methods.field(owner,actual,type)
        }
        val fields=mapOf("mId" to java.lang.Long.TYPE,"mUid" to Integer.TYPE,"mStatus" to Integer.TYPE,"mDeleted" to java.lang.Boolean.TYPE,
            "mCurrentBytes" to java.lang.Long.TYPE,"mTotalBytes" to java.lang.Long.TYPE,"mPackage" to String::class.java,"mFileName" to String::class.java,
            "mMimeType" to String::class.java).mapValues { (name,type)->field(name,type) }
        val mediaUri=generateSequence(info){it.superclass}.take(8).flatMap { it.declaredFields.asSequence() }
            .singleOrNull { it.name==(fieldNames["mMediaStoreUri"] ?: "mMediaStoreUri") && it.type==String::class.java }?.apply { isAccessible=true }
        val update=provider.getDeclaredMethod("update",Uri::class.java,ContentValues::class.java,String::class.java,Array<String>::class.java)
        check(update.returnType==Integer.TYPE)
        val signal=if(renamed==null)methods.exact(info.getDeclaredMethod("sendIntentIfRequested"),"download.terminal_row")
            else methods.method(SystemMethodQuery("download.terminal_row",info.name,renamed.second,"void",listOf(emptyList()),
                strings=listOf("sendIntentIfRequested mPackage is null","android.intent.action.DOWNLOAD_COMPLETE")))
        check(signal.returnType==Void.TYPE)
        fun restore(frame:Frame){if(frame.previous==null)updates.remove()else updates.set(frame.previous)}
        return listOf(Hook(methods.exact(update,"download.update"),"download.update",object:SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any? {
                val current=scope ?: return null
                val values=args[1] as? ContentValues
                val status=values?.getAsInteger("status")
                val id=(args[0] as? Uri)?.lastPathSegment?.toLongOrNull()
                val terminal=status==200 || status!=null && status in 400..599 && status!=490
                // Every nested update owns a frame, including metadata, pause and cancellation.
                // Otherwise its notification could be attributed to an enclosing terminal write.
                return Frame(current,updates.get(),status,id,terminal && values?.getAsInteger("deleted")!=1).also(updates::set)
            }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val frame=state as? Frame ?: return;restore(frame)
                if(error!=null || (result as? Int ?: 0)<=0 || frame.invalid)return
                if(!owns(frame.scope,FileMediaTriggers.DOWNLOAD))return
                if(frame.status!=null && !frame.qualified && frame.rowId!=null)
                    synchronized(delivered){delivered.remove("${frame.scope.user}:${frame.rowId}")}
                if(frame.previous!=null){
                    if(frame.previous.events.size+frame.events.size>1024)frame.previous.invalid=true else frame.previous.events.addAll(frame.events)
                    return
                }
                frame.events.forEach { event ->
                    val id=(event.values["downloadId"] as JsonPrimitive).long
                    val status=(event.values["status"] as JsonPrimitive).int
                    if(owns(frame.scope,FileMediaTriggers.DOWNLOAD) && synchronized(delivered){delivered.put("${event.userId}:$id",status)!=status})publish(frame.scope,event)
                }
            }
            override fun cancelled(state:Any?){(state as? Frame)?.let(::restore)}
        }),Hook(signal,"download.terminal_row",object:SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any? {
                val frame=updates.get() ?: return null
                if(!owns(frame.scope,FileMediaTriggers.DOWNLOAD) || !frame.qualified || frame.invalid || fields.getValue("mDeleted").getBoolean(receiver))return null
                val status=fields.getValue("mStatus").getInt(receiver)
                if(status!=frame.status || status!=200 && (status !in 400..599 || status==490))return null
                val id=fields.getValue("mId").getLong(receiver);val uid=fields.getValue("mUid").getInt(receiver)
                if(id<0 || uid<0)return null
                if(frame.events.size>=1024){frame.invalid=true;frame.events.clear();problem(FileMediaTriggers.DOWNLOAD,"下载终态批次超过 1024 条");return null}
                val event=TriggerEvent(provider=FileMediaTriggers.DOWNLOAD,userId=uid/100000,values=buildMap {
                    put("downloadId",JsonPrimitive(id));put("status",JsonPrimitive(status));put("result",JsonPrimitive(if(status==200)"SUCCESS" else "FAILURE"))
                    put("reason",if(status==200)JsonNull else JsonPrimitive(status))
                    mapOf("packageName" to "mPackage","path" to "mFileName","mimeType" to "mMimeType").forEach { (key,field)->
                        put(key,(fields.getValue(field).get(receiver) as? String)?.takeIf { it.length<=if(key=="path")4096 else 256 }?.let(::JsonPrimitive) ?: JsonNull)
                    }
                    put("fileName",(get("path") as? JsonPrimitive)?.contentOrNull?.substringAfterLast('/')?.let(::JsonPrimitive) ?: JsonNull)
                    mapOf("downloadedBytes" to "mCurrentBytes","totalBytes" to "mTotalBytes").forEach { (key,field)->
                        put(key,fields.getValue(field).getLong(receiver).takeIf { it>=0 }?.let(::JsonPrimitive) ?: JsonNull)
                    }
                    put("uri",(mediaUri?.get(receiver) as? String)?.takeIf { it.startsWith("content://")&&it.length<=4096 }?.let(::JsonPrimitive) ?: JsonNull)
                })
                frame.events+=event;return null
            }
        }))
    }
}
