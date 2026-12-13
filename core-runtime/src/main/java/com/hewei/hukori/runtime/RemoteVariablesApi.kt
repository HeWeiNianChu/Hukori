package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.util.concurrent.*

/** Hook peers never receive live instances. Calls read the authority with the callback's budget. */
class RemoteVariablesApi(private val owner:String,private val hookOwner:String,private val user:()->Long,
    private val protocol:()->Int={16},private val transport:(ByteArray)->ByteArray):HukoriVariablesApi() {
    private val selectedUser=user()
    private fun request(local:Boolean,operation:String,name:String="",value:VariableValue?=null,op:String="",operand:Any?=null,after:String="",key:String="",entry:DictionaryValue?=null):VariableReply {
        if(operation.startsWith("dictionary.") || value?.type==VariableType.DICTIONARY || entry!=null)check(protocol()>=16){"字典需要加载新版系统模块（协议 16）"}
        check(user()==selectedUser){"用户已切换"}
        val frame=VariableInvocation.current() ?: error("变量调用必须在指令或 Hook 表达式中执行")
        check(!local || frame.owner==owner && frame.user==selectedUser){"只能访问当前指令的参数"}
        frame.token.check()
        val deadline=minOf(frame.token.deadlineNanos,System.nanoTime()+TimeUnit.SECONDS.toNanos(1))
        val q=VariableRequest(operation,owner=if(local)owner else "",name=name,value=value,comparison=op,
            operand=json(operand),after=after,deadlineNanos=deadline,hookOwner=hookOwner,key=key,entry=entry)
        val bytes=Wire.json.encodeToString(q).toByteArray();require(bytes.size<=192*1024){"变量请求过大"}
        val task=FutureTask { check(System.nanoTime()<deadline){"变量请求已超时"};transport(bytes) }
        executor.execute(task)
        val result=try { task.get((deadline-System.nanoTime()).coerceAtLeast(1),TimeUnit.NANOSECONDS) }
        catch(error:TimeoutException){task.cancel(false);throw IllegalStateException("跨进程变量调用超时；写入结果未确认，不会自动重试",error)}
        catch(error:ExecutionException){throw IllegalStateException(error.cause?.message ?: "跨进程变量调用失败",error.cause)}
        return Wire.json.decodeFromString<VariableReply>(result.toString(Charsets.UTF_8)).also{check(it.error.isEmpty()){it.error}}
    }
    private fun json(value:Any?):JsonElement=when(value) {
        null->JsonNull;is String->JsonPrimitive(value);is Boolean->JsonPrimitive(value)
        is Byte,is Short,is Int,is Long->JsonPrimitive((value as Number).toLong())
        is java.math.BigInteger->JsonPrimitive(value.longValueExact())
        is Map<*,*>->JsonObject(value.entries.associate{(k,v)->require(k is String);k to json(v)})
        is List<*>->JsonArray(value.map(::json));else->error("对象实例不能跨进程传输")
    }
    private fun describe(local:Boolean,name:String):VariableReply=request(local,"describe",name).also{check(it.values.containsKey(name)){"变量不存在：$name"}}
    private fun read(local:Boolean,name:String):VariableValue {
        val description=describe(local,name);val value=description.values.getValue(name)
        if(value.type!=VariableType.DICTIONARY || !value.isSet)return value
        val revision=description.info[name]?.revision
        val entries=linkedMapOf<String,DictionaryValue>();var after=""
        do {
            val page=request(local,"dictionary.entries",name,after=after)
            check(revision==null || page.revision==revision){"字典在读取期间发生变化，请重新读取"}
            entries+=page.entries;after=page.next
        }while(after.isNotEmpty())
        return value.copy(dictionary=DictionaryValues.encode(entries))
    }
    private fun get(local:Boolean,name:String):Any? {
        val value=read(local,name)
        require(value.type!=VariableType.OBJECT || !value.isSet){"原始对象保存在系统进程；当前进程只能查询其状态"}
        return if(value.type==VariableType.DICTIONARY)value.dictionary?.let{remoteNode(it)}?.let{DictionaryValues.decode(it,frameIsJs())}else if(value.type==VariableType.INT64 && frameIsJs())VariableRegistry.Cell(value,VariableValues.decode(value),0).javascriptValue()else VariableValues.decode(value)
    }
    private fun frameIsJs()=VariableInvocation.current()?.language==Language.JS
    private fun checkNoInstances(node:DictionaryValue) {DictionaryValues.requireData(node)}
    private fun remoteNode(node:DictionaryValue):DictionaryValue {
        require(!(node.kind==DictionaryKind.OBJECT && node.isSet)){"原始对象保存在系统进程；请查询键状态或读取普通条目"}
        node.items.forEach(::remoteNode);node.entries.values.forEach(::remoteNode);return node
    }
    override fun dictionaryRead(node:DictionaryValue?)=node?.let{DictionaryValues.decode(remoteNode(it),frameIsJs())}
    override fun dictionary(local:Boolean,name:String):DictionaryValue? {
        val value=read(local,name);require(value.type==VariableType.DICTIONARY){"需要 Dictionary"}
        return value.dictionary?.let(::remoteNode)
    }
    override fun dictionaryEntry(local:Boolean,name:String,key:String)=request(local,"dictionary.getEntry",name,key=key).entry
    override fun dictionarySet(local:Boolean,name:String,value:Any?) {define(local,name,VariableKind.DICTIONARY,value,false)}
    override fun dictionaryPut(local:Boolean,name:String,key:String,value:Any?,objectOnly:Boolean,borrowed:Boolean,cleanup:Any?) {
        require(!objectOnly){"原始对象只能在所属系统进程保存"}
        val node=DictionaryInputs.encode(value);checkNoInstances(node)
        request(local,"dictionary.setEntry",name,key=key,entry=node)
    }
    override fun dictionaryRemove(local:Boolean,name:String,key:String)=request(local,"dictionary.deleteEntry",name,key=key).result
    override fun dictionaryKeys(local:Boolean,name:String):List<String> {
        val keys=ArrayList<String>();var after=""
        do{val page=request(local,"dictionary.keys",name,after=after);keys+=page.names;after=page.next}while(after.isNotEmpty())
        return keys
    }
    override fun dictionarySize(local:Boolean,name:String)=request(local,"dictionary.size",name).count
    override fun dictionaryClear(local:Boolean,name:String) {request(local,"dictionary.clear",name)}
    override fun dictionaryCompare(local:Boolean,name:String,key:String,op:String,value:Any?):Boolean {
        require(op!="SameInstance"){"实例身份不能跨进程比较"}
        val expected=DictionaryInputs.encode(value);checkNoInstances(expected)
        return request(local,"dictionary.compareEntry",name,key=key,op=op,entry=expected).result
    }
    override fun setGlobalObject(name:String,value:Any?,cleanup:Any?) { error("原始对象只能在其所属的系统进程中保存") }
    override fun setCommandObject(name:String,value:Any?,cleanup:Any?) { error("原始对象只能在其所属的系统进程中保存") }
    override fun borrowGlobalObject(name:String,value:Any?) { error("原始对象不能跨进程借用") }
    override fun borrowCommandObject(name:String,value:Any?) { error("原始对象不能跨进程借用") }
    override fun getGlobalVar(name:String)=get(false,name)
    override fun getCommandParam(name:String)=get(true,name)
    override fun createGlobalVar(name:String,type:String,value:Any?){define(false,name,VariableKind.parse(type),value,true)}
    override fun createCommandParam(name:String,type:String,value:Any?){define(true,name,VariableKind.parse(type),value,true)}
    private fun define(local:Boolean,name:String,kind:VariableKind,value:Any?,create:Boolean) {
        val encoded=if(kind==VariableKind.OBJECT){require(value==null){"不能保存其他进程的原始实例"};kind.empty()}else VariableValues.encode(kind,if(kind==VariableKind.DICTIONARY && value!=null)DictionaryInputs.encode(value).also{checkNoInstances(it)}else value)
        request(local,if(create)"create" else "set",name,encoded)
    }
    override fun setGlobalVar(name:String,value:Any?){define(false,name,VariableKind.of(describe(false,name).values.getValue(name)),value,false)}
    override fun setCommandParam(name:String,value:Any?){define(true,name,VariableKind.of(describe(true,name).values.getValue(name)),value,false)}
    override fun hasGlobalVar(name:String)=request(false,"describe",name).result
    override fun hasCommandParam(name:String)=request(true,"describe",name).result
    override fun isGlobalVarSet(name:String)=request(false,"describe",name).values[name]?.isSet==true
    override fun isCommandParamSet(name:String)=request(true,"describe",name).values[name]?.isSet==true
    override fun clearGlobalVar(name:String){request(false,"clear",name)}
    override fun clearCommandParam(name:String){request(true,"clear",name)}
    override fun deleteGlobalVar(name:String)=request(false,"delete",name).result
    override fun deleteCommandParam(name:String)=request(true,"delete",name).result
    private fun names(local:Boolean):List<String>{val names=ArrayList<String>();var after="";do{val page=request(local,"names",after=after);names+=page.names;after=page.next}while(after.isNotEmpty());return names}
    override fun listGlobalVarNames()=names(false)
    override fun listCommandParamNames()=names(true)
    override fun describeGlobalVar(name:String)=request(false,"describe",name).info[name]
    override fun describeCommandParam(name:String)=request(true,"describe",name).info[name]
    private fun compare(local:Boolean,name:String,op:String,expected:Any?):Boolean {
        val kind=describe(local,name).values.getValue(name).type
        return if(kind==VariableType.DICTIONARY) {
            val node=DictionaryInputs.encode(expected);checkNoInstances(node)
            request(local,"compare",name,op=op,entry=node).result
        }else request(local,"compare",name,op=op,operand=expected).result
    }
    override fun compareGlobalVar(name:String,op:String,expected:Any?)=compare(false,name,op,expected)
    override fun compareCommandParam(name:String,op:String,expected:Any?)=compare(true,name,op,expected)
    override fun updateGlobalVar(name:String,op:String,value:Any?){if(op in listOf("Set","Override"))setGlobalVar(name,value)else request(false,"update",name,op=op,operand=value)}
    override fun updateCommandParam(name:String,op:String,value:Any?){if(op in listOf("Set","Override"))setCommandParam(name,value)else request(true,"update",name,op=op,operand=value)}
    override fun readCommandParam(name:String):Any?=read(true,name).let{require(it.type!=VariableType.OBJECT);if(it.type==VariableType.DICTIONARY)it.dictionary?.let{n->dictionaryRead(n)}else it.value()}
    fun readGlobalVar(name:String):Any?=read(false,name).let{require(it.type!=VariableType.OBJECT);if(it.type==VariableType.DICTIONARY)it.dictionary?.let{n->dictionaryRead(n)}else it.value()}
    fun writeGlobalVar(name:String,value:String){writeGlobalVarWithOp(name,value,3)}
    fun writeGlobalVarWithOp(name:String,value:String,op:Int){request(false,"legacyUpdate",name,op=op.toString(),operand=value)}
    override fun flushVariables(){request(false,"flush")}
    companion object {
        private val executor=ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,ArrayBlockingQueue(32),ThreadFactory{Thread(it,"hukori-variable-rpc").apply{isDaemon=true}})
        fun canReload()=executor.activeCount==0 && executor.queue.isEmpty()
        fun closeTransport(){executor.shutdown()}
    }
}
