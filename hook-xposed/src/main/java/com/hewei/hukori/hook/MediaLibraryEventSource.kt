package com.hewei.hukori.hook

import android.content.Context
import android.net.Uri
import com.hewei.hukori.discovery.SystemMethodQuery
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.lang.reflect.*

/** SQL row callbacks are provisional. Only a verified transaction/outer operation can publish them. */
internal class MediaLibraryEventSource(context:Context,loader:ClassLoader,
    install:(Executable,String,SystemEventSources.Observer)->AutoCloseable,emit:(TriggerEvent,Long)->Unit,
    problem:(String,String?)->Unit):FileMediaPeerSource(context,loader,install,emit,problem) {
    private data class Captured(val scope:Scope,val event:TriggerEvent)
    private data class Operation(val previous:Operation?,val batch:MediaTransactionEvents.Batch<Captured>,val values:android.content.ContentValues?,val insert:Boolean)
    private val operations=ThreadLocal<Operation>()
    private val transactions=MediaTransactionEvents<Captured>()
    private var legacy=false
    private var legacySource:LegacyMediaEventSource?=null
    override fun warnings():Map<String,String> {
        // Ordinary plan publication may reuse this source. Do not report recovery while
        // its bounded transaction ledger still refuses every new transaction.
        if(transactions.capacityExhausted())return FileMediaTriggers.media.associateWith {
            "媒体事务来源容量已耗尽，需停止相关媒体监听后重新启用"
        }
        return if(legacy)mapOf(FileMediaTriggers.MEDIA_ADDED to "旧版来源已支持插入；pending 转为正式发布的行快照尚未适配",FileMediaTriggers.MEDIA_DELETED to "旧版来源已支持彻底删除；回收站状态转换的行快照尚未适配")else emptyMap()
    }
    override fun reset(){transactions.clear();legacySource?.reset()}
    private fun add(batch:MediaTransactionEvents.Batch<Captured>,rows:List<Captured>) {
        if(!transactions.append(batch,rows))FileMediaTriggers.media.forEach { problem(it,"媒体事务事件超过容量，已停止派发本批次") }
    }
    private fun finish(batch:MediaTransactionEvents.Batch<Captured>){if(!batch.invalid)batch.rows.forEach { publish(it.scope,it.event) }}
    override fun prepare(methods:FileMediaSourceMethods):List<Hook> {
        val helper=methods.type("com.android.providers.media.DatabaseHelper") ?: run {
            legacy=true
            val source=LegacyMediaEventSource({android.os.Process.myUid()/100000},{scope},{token,event->publish(token as Scope,event)},problem)
            legacySource=source
            return source.prepare(methods).map { Hook(it.method,it.id,it.observer) }
        }
        val row=methods.type("com.android.providers.media.dao.FileRow")
        legacy=row==null
        val provider=requireNotNull(methods.type("com.android.providers.media.MediaProvider"))
        val transaction=helper.getDeclaredField("mTransactionState").apply { check(type==ThreadLocal::class.java);isAccessible=true }
        val txType=requireNotNull(methods.type("com.android.providers.media.DatabaseHelper\$TransactionState"))
        val successful=methods.field(txType,"successful",Boolean::class.javaPrimitiveType!!)
        val recovering=helper.declaredMethods.singleOrNull { it.name=="isDatabaseRecovering" && it.parameterCount==0 && it.returnType==Boolean::class.javaPrimitiveType }
            ?.apply { isAccessible=true }
        fun tx(receiver:Any?)=(transaction.get(receiver) as ThreadLocal<*>).get()
        val getters=mapOf("id" to "getId","volume" to "getVolumeName","path" to "getPath","owner" to "getOwnerPackageName",
            "type" to "getMediaType","pending" to "isPending","trash" to "isTrashed").mapValues { (key,name)->
            row?.getDeclaredMethod(name)?.apply { check(returnType==when(key){"id"->java.lang.Long.TYPE;"type"->Integer.TYPE;"pending","trash"->java.lang.Boolean.TYPE;else->String::class.java});isAccessible=true }
        }
        val user=row?.declaredMethods?.singleOrNull { it.name=="getUserId" && it.parameterCount==0 && it.returnType==Integer.TYPE }?.apply { isAccessible=true }
        data class Snapshot(val id:Long,val volume:String,val path:String?,val owner:String?,val type:String,val pending:Boolean?,val trash:Boolean?,val user:Int) {
            fun identity()=MediaRowTransitions.Row(id,volume,type,pending,trash)
            fun values()=buildMap<String,JsonElement> {
                put("mediaId",JsonPrimitive(id));put("volume",JsonPrimitive(volume));put("mediaType",JsonPrimitive(type))
                val collection=when(type){"IMAGE"->"images/media";"VIDEO"->"video/media";else->"audio/media"}
                put("uri",JsonPrimitive("content://media/${Uri.encode(volume)}/$collection/$id"))
                put("path",path?.let(::JsonPrimitive) ?: JsonNull);put("fileName",path?.substringAfterLast('/')?.let(::JsonPrimitive) ?: JsonNull)
                put("packageName",owner?.let(::JsonPrimitive) ?: JsonNull);put("mimeType",JsonNull)
            }
        }
        fun snapshot(value:Any):Snapshot? {
            fun get(key:String)=requireNotNull(getters.getValue(key)).invoke(value)
            val type=when(get("type") as Int){1->"IMAGE";2->"AUDIO";3->"VIDEO";else->"OTHER"}
            val id=get("id") as Long;val volume=(get("volume") as? String)?.takeIf { it.isNotBlank()&&it.length<=256 } ?: return null
            val actualUser=(user?.invoke(value) as? Int)?.takeIf { it>=0 } ?: android.os.Process.myUid()/100000
            if(id<0)return null
            return Snapshot(id,volume,(get("path") as? String)?.takeIf { it.length<=4096 },(get("owner") as? String)?.takeIf { it.length<=256 },type,get("pending") as Boolean,get("trash") as Boolean,actualUser)
        }
        val hooks=ArrayList<Hook>()
        provider.declaredMethods.filter { it.name in setOf("insert","insertFile","update","delete","bulkInsert","applyBatch") && !Modifier.isAbstract(it.modifiers) }.forEach { method ->
            hooks+=Hook(methods.exact(method,"media.operation.${method.name}.${method.parameterCount}"),"media.operation.${method.name}.${method.parameterCount}",object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any? {
                    if(scope==null)return null
                    return Operation(operations.get(),MediaTransactionEvents.Batch(),args.filterIsInstance<android.content.ContentValues>().singleOrNull(),method.name in setOf("insert","insertFile")).also(operations::set)
                }
                private fun restore(op:Operation){if(op.previous==null)operations.remove()else operations.set(op.previous)}
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    val op=state as? Operation ?: return;restore(op)
                    if(error!=null)return
                    if(op.previous!=null){if(op.batch.invalid)op.previous.batch.invalid=true else add(op.previous.batch,op.batch.rows)}else finish(op.batch)
                }
                override fun cancelled(state:Any?){(state as? Operation)?.let(::restore)}
            })
        }
        val end=helper.getDeclaredMethod("endTransactionInternal")
        hooks+=Hook(methods.exact(end,"media.commit"),"media.commit",object:SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any?=tx(receiver)?.let { it to successful.getBoolean(it) }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val captured=state as? Pair<*,*> ?: return
                val transaction=requireNotNull(captured.first)
                transactions.finish(transaction,error==null&&captured.second==true).forEach { publish(it.scope,it.event) }
            }
            override fun cancelled(state:Any?){(state as? Pair<*,*>)?.let { it.first?.let { tx->transactions.finish(tx,false) } }}
        })
        for(name in listOf("onInsert","onUpdate","onDelete")) {
            val listener=requireNotNull(methods.type("com.android.providers.media.DatabaseHelper\$OnFilesChangeListener"))
            val layout=listener.declaredMethods.single { it.name==name }
            val args=layout.parameterTypes.map(SystemSourceMethods::typeName)
            val method=methods.method(SystemMethodQuery("media.$name",provider.name,name,"void",listOf(args),nestedClass=true))
            hooks+=Hook(method,"media.$name",object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any? {
                    val captured=scope ?: return null
                    if(recovering?.invoke(args[0])==true)return null
                    fun legacy():Snapshot? {
                        check(args.size==when(name){"onInsert"->5;"onDelete"->7;else->11}) { "旧媒体行参数布局不符" }
                        val type=when(args[3] as Int){1->"IMAGE";2->"AUDIO";3->"VIDEO";else->return null}
                        val values=generateSequence(operations.get()){it.previous}.firstOrNull { it.values!=null && it.insert }?.values
                        val path=when(name){"onDelete"->args[6] as? String;"onUpdate"->args[10] as? String;else->values?.getAsString("_data")}
                        val owner=when(name){"onDelete"->args[5] as? String;"onUpdate"->args[8] as? String;else->values?.getAsString("owner_package_name")}
                        return Snapshot(args[2] as Long,args[1] as String,path?.takeIf { it.length<=4096 },owner?.takeUnless { it=="null" },type,
                            if(values!=null)values.getAsInteger("is_pending")==1 else null,if(values!=null)values.getAsInteger("is_trashed")==1 else null,
                            android.os.Process.myUid()/100000)
                    }
                    val old=if(row!=null)snapshot(requireNotNull(args[1]))else legacy()
                    val next=if(row!=null&&name=="onUpdate")snapshot(requireNotNull(args[2]))else old
                    val events=MediaRowTransitions.changes(name,old?.identity(),next?.identity()).map { change ->
                        val insertion=change==MediaRowTransitions.Change.INSERTED || change==MediaRowTransitions.Change.PUBLISHED
                        val snapshot=requireNotNull(if(insertion)next else old)
                        val stage=if(insertion)mapOf("stage" to JsonPrimitive(change.name),"published" to
                            if(snapshot.pending!=null && snapshot.trash!=null)JsonPrimitive(!snapshot.pending&&!snapshot.trash)else JsonNull)
                            else mapOf("deletion" to JsonPrimitive(change.name))
                        TriggerEvent(provider=if(insertion)FileMediaTriggers.MEDIA_ADDED else FileMediaTriggers.MEDIA_DELETED,
                            userId=snapshot.user,values=snapshot.values()+stage)
                    }
                    return events.map { Captured(captured,it) }
                }
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    if(error!=null)return
                    @Suppress("UNCHECKED_CAST") val rows=state as? List<Captured> ?: return
                    if(rows.isEmpty())return
                    val transactionState=tx(args[0])
                    if(transactionState!=null) {
                        if(!transactions.append(transactionState,rows))FileMediaTriggers.media.forEach { problem(it,"媒体事务超过容量，已忽略本批次") }
                    } else operations.get()?.batch?.let { add(it,rows) } ?: FileMediaTriggers.media.forEach { problem(it,"媒体行事件缺少可验证的提交边界") }
                }
            })
        }
        return hooks
    }
}
