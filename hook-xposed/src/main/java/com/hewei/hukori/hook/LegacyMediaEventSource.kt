package com.hewei.hukori.hook

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.lang.reflect.Method

/** Android 10's document notifications are provisional and must remain inside the CRUD/batch boundary. */
internal class LegacyMediaEventSource(private val user:()->Int,private val capture:()->Any?,private val emit:(Any,TriggerEvent)->Unit,
    private val problem:(String,String?)->Unit) {
    private class Frame(val previous:Frame?,val token:Any?,val values:ContentValues?,val operation:String,val deleteId:Long?,val enclosingTransactions:List<Transaction>) {
        val events=ArrayList<TriggerEvent>();var failed=false
    }
    private val operations=ThreadLocal<Frame>()
    private class Transaction(val helper:Any,val internal:Boolean) {
        var successful=false;var failed=false;val rows=ArrayList<Pair<Any,TriggerEvent>>()
    }
    private val transactions=java.util.IdentityHashMap<Thread,MutableList<Transaction>>()
    private var overflowed=false
    private fun currentTransactions()=synchronized(transactions){transactions[Thread.currentThread()]}
    private fun clearCurrent()=synchronized(transactions){transactions.remove(Thread.currentThread())}
    fun reset()=synchronized(transactions){transactions.clear();overflowed=false}
    data class Entry(val method:Method,val id:String,val observer:SystemEventSources.Observer)
    fun prepare(methods:FileMediaSourceMethods):List<Entry> {
        val provider=requireNotNull(methods.type("com.android.providers.media.MediaProvider"))
        val documents=requireNotNull(methods.type("com.android.providers.media.MediaDocumentsProvider"))
        val entries=ArrayList<Entry>()
        val helper=requireNotNull(methods.type("com.android.providers.media.MediaProvider\$DatabaseHelper"))
        val internal=methods.field(helper,"mInternal",java.lang.Boolean.TYPE)
        for(name in listOf("beginTransaction","setTransactionSuccessful","endTransaction")) {
            val method=helper.getDeclaredMethod(name);check(method.returnType==Void.TYPE)
            entries+=Entry(methods.exact(method,"media.legacy.$name"),"media.legacy.$name",object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any?=if(name=="beginTransaction")null else currentTransactions()?.lastOrNull { it.helper===receiver }
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    if(name=="beginTransaction") {
                        if(error==null && capture()!=null) {
                            val current=synchronized(transactions) {
                                if(overflowed)return
                                if(Thread.currentThread() !in transactions && transactions.size>=64){overflowed=true;transactions.clear();return}
                                transactions.getOrPut(Thread.currentThread()){ArrayList()}
                            }
                            if(current.size>=16) { synchronized(transactions){overflowed=true;transactions.clear()};return }
                            current+=Transaction(requireNotNull(receiver),internal.getBoolean(receiver))
                        }
                        return
                    }
                    val tx=state as? Transaction ?: return
                    if(name=="setTransactionSuccessful"){if(error==null)tx.successful=true;return}
                    val current=currentTransactions() ?: return;current.remove(tx)
                    if(current.isEmpty())clearCurrent()
                    if(error==null && tx.successful && !tx.failed) {
                        val parent=current.lastOrNull { it.helper===tx.helper }
                        if(parent!=null) {
                            if(parent.rows.size+tx.rows.size>1024){parent.failed=true;parent.rows.clear()}else parent.rows.addAll(tx.rows)
                        } else tx.rows.forEach { (token,event)->emit(token,event) }
                    } else current.filter { it.helper===tx.helper }.forEach { it.failed=true;it.rows.clear() }
                }
                override fun cancelled(state:Any?) {
                    val tx=state as? Transaction ?: return
                    currentTransactions()?.let { it.remove(tx);if(it.isEmpty())clearCurrent() }
                }
            })
        }
        provider.declaredMethods.filter { it.name in setOf("insert","insertFile","delete","bulkInsert","applyBatch","update") }.forEach { method ->
            entries+=Entry(methods.exact(method,"media.legacy.operation.${method.name}.${method.parameterCount}"),"media.legacy.operation.${method.name}.${method.parameterCount}",object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any=Frame(operations.get(),capture(),args.filterIsInstance<ContentValues>().singleOrNull(),method.name,
                    args.filterIsInstance<Uri>().firstOrNull()?.lastPathSegment?.toLongOrNull(),currentTransactions()?.toList().orEmpty()).also(operations::set)
                private fun restore(frame:Frame){if(frame.previous==null)operations.remove()else operations.set(frame.previous)}
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    val frame=state as? Frame ?: return;restore(frame)
                    if(error!=null || frame.failed || synchronized(transactions){overflowed} || result is Int && result<=0 || method.name=="insert"&&result==null)return
                    // Old document notifications precede SQL. A partial/zero delete is not proof
                    // for every announced row, so preserve the gap instead of fabricating events.
                    if(method.name=="delete" && result is Int && frame.events.size>result) {
                        problem(FileMediaTriggers.MEDIA_DELETED,"旧版删除行通知与提交数量不一致，已忽略无法确认的批次");return
                    }
                    val committed=ArrayList<TriggerEvent>()
                    for(event in frame.events) {
                        val isInternal=(event.values["volume"] as? JsonPrimitive)?.content=="internal"
                        val tx=currentTransactions()?.lastOrNull { it.internal==isInternal }
                        if(method.name=="delete" && event.provider==FileMediaTriggers.MEDIA_DELETED &&
                            !LegacyMediaDeletionProof.confirmed((event.values.getValue("mediaId") as JsonPrimitive).long,
                                result as? Int ?: 0,frame.deleteId,tx!=null && frame.enclosingTransactions.any { it===tx })) {
                            problem(FileMediaTriggers.MEDIA_DELETED,"旧版批量删除缺少逐行提交凭据，已忽略无法确认的记录")
                            continue
                        }
                        if(tx==null)committed+=event else frame.token?.let { token ->
                            if(tx.rows.size>=1024){tx.failed=true;tx.rows.clear();problem(event.provider,"旧版媒体事务超过容量")}
                            else if(!tx.failed)tx.rows+=token to event
                        }
                    }
                    frame.events.clear();frame.events.addAll(committed)
                    if(frame.previous!=null){
                        if(frame.previous.events.size+frame.events.size>1024){frame.previous.failed=true;frame.previous.events.clear();problem(FileMediaTriggers.MEDIA_ADDED,"旧版媒体批次超过容量");problem(FileMediaTriggers.MEDIA_DELETED,"旧版媒体批次超过容量")}
                        else frame.previous.events.addAll(frame.events)
                    } else frame.token?.let { token -> frame.events.forEach { emit(token,it) } }
                }
                override fun cancelled(state:Any?){(state as? Frame)?.let(::restore)}
            })
        }
        for(name in listOf("onMediaStoreInsert","onMediaStoreDelete")) {
            val method=documents.getDeclaredMethod(name,Context::class.java,String::class.java,Integer.TYPE,java.lang.Long.TYPE)
            check(method.returnType==Void.TYPE)
            entries+=Entry(methods.exact(method,"media.legacy.$name"),"media.legacy.$name",object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any? {
                    val frame=operations.get() ?: return null
                    if(frame.failed || synchronized(transactions){overflowed})return null
                    val id=args[3] as Long;if(id<0)return null // collection invalidation, not a new record
                    val volume=args[1] as String
                    val type=when(args[2] as Int){1->"IMAGE";2->"AUDIO";3->"VIDEO";else->return null}
                    val insertion=name=="onMediaStoreInsert"
                    // Updates use this notification for invalidation too. Only an actual insertion counts.
                    val insert=generateSequence(frame){it.previous}.firstOrNull { it.operation in setOf("insert","insertFile") }
                    if(insertion&&insert==null)return null
                    val values=if(insertion)insert?.values else null
                    val path=values?.getAsString("_data")?.takeIf { it.length<=4096 }
                    val collection=when(type){"IMAGE"->"images/media";"VIDEO"->"video/media";else->"audio/media"}
                    val event=TriggerEvent(provider=if(insertion)FileMediaTriggers.MEDIA_ADDED else FileMediaTriggers.MEDIA_DELETED,userId=user(),values=buildMap {
                        put("uri",JsonPrimitive("content://media/${Uri.encode(volume)}/$collection/$id"));put("volume",JsonPrimitive(volume));put("mediaId",JsonPrimitive(id));put("mediaType",JsonPrimitive(type))
                        put("path",path?.let(::JsonPrimitive) ?: JsonNull);put("fileName",path?.substringAfterLast('/')?.let(::JsonPrimitive) ?: JsonNull)
                        put("packageName",values?.getAsString("owner_package_name")?.let(::JsonPrimitive) ?: JsonNull);put("mimeType",values?.getAsString("mime_type")?.let(::JsonPrimitive) ?: JsonNull)
                        if(insertion){put("stage",JsonPrimitive("INSERTED"));put("published",if(values==null)JsonNull else JsonPrimitive(values.getAsInteger("is_pending")!=1))}
                        else put("deletion",JsonPrimitive("PERMANENT"))
                    })
                    return frame to event
                }
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    if(error!=null)return
                    @Suppress("UNCHECKED_CAST") val captured=state as? Pair<Frame,TriggerEvent> ?: return
                    val (frame,event)=captured
                    if(frame.events.size>=1024){frame.failed=true;frame.events.clear();problem(event.provider,"旧版媒体批次超过容量")}else if(!frame.failed)frame.events+=event
                }
            })
        }
        return entries
    }
}
