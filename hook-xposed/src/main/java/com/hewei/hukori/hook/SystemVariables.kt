package com.hewei.hukori.hook

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Owns per-user caches; changing the foreground user never gives a script another user's objects. */
class SystemVariables(private val users:UserStores,private val notify:(Int,P.Commit)->Unit) : AutoCloseable {
    private val registries=ConcurrentHashMap<Int,VariableRegistry>()
    private val commits=ConcurrentHashMap<Int,ReentrantLock>()
    private fun lock(user:Int)=commits.computeIfAbsent(user){ReentrantLock()}
    private fun domain(owner:String)=if(owner.isEmpty())"globals" else CommandParameterStorage.domain(owner)
    fun registry(user:Int):VariableRegistry=registries.computeIfAbsent(user) {
        VariableRegistry(object:VariablePersistence {
            override fun load(owner:String):Map<String,VariableValue>?=users.withUser(user) {
                val s=users.get(user).store
                if(owner.isNotEmpty() && s.entry(CommandParameterStorage.INITIALIZED,owner)==null)return@withUser null
                buildMap {var after="";while(true){val page=s.entries(domain(owner),after);page.forEach{put(it.key,Wire.json.decodeFromString<VariableValue>(it.value.toStringUtf8()).let{v->if(it.secret)v.copy(secret=true)else v})};if(page.size<200)break;after=page.last().key}}
            }
            override fun save(changes:List<VariableChange>) {
                val result=lock(user).withLock { users.withUser(user) {
                    val opened=users.get(user);check(!opened.readOnly){"变量存储只读"};val s=opened.store
                    val m=P.Mutation.newBuilder() // Serialized by the store transaction, no rule snapshot replacement.
                    val domains=changes.map{it.owner}.distinct().associateWith(::domain)
                    changes.filter{it.name.isNotEmpty()}.forEach { c ->
                        val e=P.Entry.newBuilder().setDomain(domains.getValue(c.owner)).setKey(c.name)
                            .setSecret(c.value?.secret==true)
                        if(c.value==null)m.addRemoves(e)else m.addPuts(e.setValue(ByteString.copyFromUtf8(Wire.json.encodeToString(VariableValues.durable(requireNotNull(c.value))))))
                    }
                    changes.map{it.owner}.filter{it.isNotEmpty()}.distinct().forEach{owner->
                        val marker=P.Entry.newBuilder().setDomain(CommandParameterStorage.INITIALIZED).setKey(owner)
                        if(s.rule(owner)==null)m.addRemoves(marker)else m.addPuts(marker.setValue(ByteString.copyFromUtf8("1")))
                    }
                    s.commit(m.build()).also { check(it.durable){"变量保存尚未落盘"} }
                }}
                notify(user,result)
            }
        })
    }
    fun command(user:Int,owner:String):VariableRegistry.Space {
        require(owner.isNotEmpty())
        registry(user).findCommand(owner)?.let{return it}
        val r=users.withUser(user){users.get(user).store.rule(owner)?.let(RuleCodec::decode)} ?: error("指令不存在")
        return registry(user).command(r)
    }
    fun request(user:Int,request:VariableRequest,waitForSave:Boolean=true):VariableReply {
        check(request.deadlineNanos==0L || System.nanoTime()<request.deadlineNanos){"变量请求已超时"}
        val r=registry(user)
        val reply=r.withDeadline(request.deadlineNanos) { performRequest(user,request,waitForSave,r) }
        return if(waitForSave)reply.copy(generation=users.withUser(user){users.get(user).store.generation()})else reply
    }
    private fun performRequest(user:Int,request:VariableRequest,waitForSave:Boolean,r:VariableRegistry):VariableReply {
        val space=if(request.owner.isEmpty())r.global else command(user,request.owner)
        if(request.operation.startsWith("dictionary."))return dictionaryRequest(r,space,request,waitForSave)
        when(request.operation) {
            "list","names" -> {
                val (page,next)=r.page(space,request.after,request.limit)
                if(request.operation=="names")return VariableReply(names=page.keys.toList(),next=next)
                return VariableReply(page.mapValues{if(request.metadataOnly && it.value.definition.type==VariableType.DICTIONARY)it.value.definition.copy(dictionary=null)else wireValue(it.value.definition)},page.mapValues{r.info(space,it.key,it.value)!!},next,status=r.status(space))
            }
            "read","describe" -> {
                val cell=r.cell(space,request.name) ?: return VariableReply()
                val value=if(request.operation=="describe" && cell.definition.type==VariableType.DICTIONARY)cell.definition.copy(dictionary=null)else wireValue(cell.definition)
                return VariableReply(mapOf(request.name to value),mapOf(request.name to r.info(space,request.name,cell)!!),result=true)
            }
            "create" -> {val value=requireNotNull(request.value);VariableValues.validate(value);value.dictionary?.let(DictionaryValues::requireData);r.create(space,request.name,VariableKind.of(value),VariableValues.decode(value))}
            "set" -> {val value=requireNotNull(request.value);VariableValues.validate(value);value.dictionary?.let(DictionaryValues::requireData);r.set(space,request.name,VariableValues.decode(value),expectedKind=VariableKind.of(value))}
            "legacyUpdate" -> {
                val host=object:RuntimeHost {
                    override val context:Any?=null;override val process="system_server";override val uid=1000
                    override val variables=r
                    override fun snapshot()=RuleSnapshot();override fun update(change:(RuleSnapshot)->RuleSnapshot)=error("unsupported")
                    override fun workingDirectory()="";override fun shell(node:ScriptNode,token:RunToken):ShellResult=error("unsupported")
                }
                ShortXBridge(host){it.id}.writeGlobalVarWithOp(request.name,(request.operand as JsonPrimitive).content,request.comparison.toInt())
            }
            "edit" -> r.edit(space,request.name,request.nextName,requireNotNull(request.value),request.expectedRevision)
            "define" -> r.define(space,request.name,requireNotNull(request.value),request.expectedRevision,request.createOnly)
            "clear" -> r.clear(space,request.name)
            "delete" -> {val removed=r.delete(space,request.name,request.expectedRevision);if(waitForSave)r.flush();return VariableReply(result=removed,status=r.status(space))}
            "rename" -> r.rename(space,request.name,request.nextName,request.expectedRevision)
            "update" -> r.modify(space,request.name,request.comparison,CapabilityRules.plain(request.operand))
            "compare" -> return VariableReply(result=r.compare(space,request.name,request.comparison,request.entry ?: CapabilityRules.plain(request.operand)))
            "flush" -> r.flush()
            else -> error("不支持的变量操作：${request.operation}")
        }
        if(waitForSave && request.operation!="compare")r.flush() // Management saves explicitly wait for durability.
        return VariableReply(result=true,status=r.status(space))
    }
    private fun wireValue(value:VariableValue)=value.copy(dictionary=value.dictionary?.let(::wireNode))
    private fun wireNode(node:DictionaryValue):DictionaryValue=when(node.kind) {
        DictionaryKind.OBJECT->node.copy(instance=null)
        DictionaryKind.LIST->node.copy(items=node.items.map(::wireNode))
        DictionaryKind.DICTIONARY->node.copy(entries=node.entries.mapValues{wireNode(it.value)})
        else->node
    }
    private fun dictionaryRequest(r:VariableRegistry,space:VariableRegistry.Space,q:VariableRequest,wait:Boolean):VariableReply {
        val cell=r.dictionary(space,q.name);val root=cell.definition.dictionary
        when(q.operation) {
            "dictionary.getEntry"->{VariableValues.name(q.key);val entry=root?.entries?.get(q.key);return VariableReply(result=entry!=null,entry=entry?.let(::wireNode),revision=cell.revision)}
            "dictionary.size"->return VariableReply(count=root?.entries?.size ?: 0,revision=cell.revision)
            "dictionary.keys","dictionary.entries"->{
                require(q.limit in 1..200)
                val selected=linkedMapOf<String,DictionaryValue>();var bytes=0;var next=""
                val keys=root?.keys().orEmpty();val start=keys.binarySearch(q.after).let{if(it>=0)it+1 else -it-1}
                for(index in start until keys.size) {
                    val key=keys[index]
                    val entry=if(q.operation=="dictionary.keys")DictionaryValue(DictionaryKind.NULL)else wireNode(root!!.entries.getValue(key))
                    val size=if(q.operation=="dictionary.keys")key.length*3+8 else Wire.json.encodeToString(entry).toByteArray().size+key.length*3+8
                    require(size<180*1024){"字典条目超过跨进程传输限制"}
                    if(selected.size==q.limit || bytes+size>180*1024){next=selected.keys.last();break}
                    selected[key]=entry;bytes+=size
                }
                return VariableReply(names=selected.keys.toList(),entries=if(q.operation.endsWith("entries"))selected else emptyMap(),next=next,revision=cell.revision)
            }
            "dictionary.clear"->r.clearDictionary(space,q.name)
            "dictionary.setEntry"->{val entry=requireNotNull(q.entry);require(!hasLiveDeclaration(entry)){"不能从其他进程写入实例"};r.setDictionaryEntry(space,q.name,q.key,entry,q.expectedRevision,createOnly=q.createOnly)}
            "dictionary.deleteEntry"->{val removed=r.removeDictionaryEntry(space,q.name,q.key,q.expectedRevision);if(wait)r.flush();return VariableReply(result=removed,status=r.status(space))}
            "dictionary.compareEntry"->return VariableReply(result=r.compareDictionaryEntry(space,q.name,q.key,q.comparison,q.entry ?: CapabilityRules.plain(q.operand)))
            else->error("未知字典操作")
        }
        if(wait)r.flush()
        return VariableReply(result=true,status=r.status(space))
    }
    private fun hasLiveDeclaration(n:DictionaryValue):Boolean=(n.kind==DictionaryKind.OBJECT && n.isSet) || n.items.any(::hasLiveDeclaration) || n.entries.values.any(::hasLiveDeclaration)
    fun hasObjects()=registries.values.any{it.hasObjects()}
    fun flush(user:Int){registries[user]?.flush()}
    /** Management mutations join the same authority. Rule edits do not replace mutable parameters. */
    fun commit(user:Int,mutation:P.Mutation,perform:()->P.Commit):P.Commit {
        val r=registry(user)
        val result=r.persistenceBarrier { lock(user).withLock {
            val globals=mutation.putsList.filter{it.domain=="globals"}
            val removals=mutation.removesList.filter{it.domain=="globals"}
            globals.forEach{entry->
                VariableValues.name(entry.key)
                val value=Wire.json.decodeFromString<VariableValue>(entry.value.toStringUtf8())
                VariableValues.validate(value);value.dictionary?.let(DictionaryValues::requireData);require(value.type!=VariableType.OBJECT || !value.isSet){"对象声明不能携带活实例"}
            }
            // Definitions embedded in edited rules are seeds only. Never replace live parameter values.
            mutation.deletesList.forEach{id->users.withUser(user){users.get(user).store.rule(id)?.let{r.command(RuleCodec.decode(it))}}}
            val before=users.withUser(user){users.get(user).store.generation()}
            val result=perform()
            if(result.generation<=before)return@withLock result // Idempotent request replay must not overwrite newer live values.
            mutation.deletesList.forEach { id ->
                val definition=users.withUser(user){users.get(user).store.rule(id)}
                if(definition==null)r.retireCommand(id)
            }
            mutation.upsertsList.forEach { incoming -> r.registerNew(RuleCodec.decode(incoming)) }
            removals.forEach{r.delete(r.global,it.key)}
            globals.forEach{entry->r.define(r.global,entry.key,Wire.json.decodeFromString<VariableValue>(entry.value.toStringUtf8()).let{it.copy(secret=it.secret || entry.secret)})}
            result
        } }
        return result.toBuilder().setGeneration(users.withUser(user){users.get(user).store.generation()}).build()
    }
    fun reset(user:Int,perform:()->Unit) { registry(user).reset(perform) }
    fun occurrenceCounters():Map<String,Long> = mapOf(
        "变量事件队列溢出" to registries.values.sumOf{it.occurrences.overflow},
        "变量事件处理失败" to registries.values.sumOf{it.occurrences.failures.get()})
    fun occurrenceErrors():Map<String,String> = registries.entries.mapNotNull { (user,registry) ->
        registry.occurrences.lastError.takeIf(String::isNotEmpty)?.let{"variableEvents:$user" to it}
    }.toMap()
    override fun close(){
        var failure:Throwable?=null
        registries.entries.toList().forEach { (user,registry)->
            try {registry.close();check(registry.awaitClosed(2000)){"variable_workers_busy:$user"};registries.remove(user,registry)}
            catch(t:Throwable){if(failure==null)failure=t else if(failure!==t)failure!!.addSuppressed(t)}
        }
        failure?.let{throw it}
    }
}
