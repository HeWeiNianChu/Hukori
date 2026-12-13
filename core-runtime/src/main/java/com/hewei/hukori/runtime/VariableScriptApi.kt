package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.mozilla.javascript.*
import org.mozilla.javascript.Function

/** The active caller, not a stored bridge or user-provided ID, determines private access. */
object VariableInvocation {
    data class Frame(val owner:String,val user:Long,val token:RunToken,val language:Language)
    private val current=ThreadLocal<Frame>()
    fun current():Frame?=current.get()
    fun <T> enter(frame:Frame,block:()->T):T {
        val old=current.get();current.set(frame)
        try{return block()}finally{if(old==null)current.remove()else current.set(old)}
    }
}
class ScriptVariables(val registry:VariableRegistry,val command:VariableRegistry.Space,
    private val host:RuntimeHost,private val user:Long=host.executionScope()) {
    fun scope(local:Boolean):VariableRegistry.Space {
        host.checkScope(user)
        val caller=VariableInvocation.current()
        caller?.token?.check()
        if(local)check(caller!=null && caller.user==user && caller.owner==command.owner) { "只能访问当前指令的参数" }
        return if(local)command else registry.global
    }
}

/** Inherited by the single public hukori/shortx facade. No facade owns an execution log or token. */
open class HukoriVariablesApi(private val variables:ScriptVariables?=null) {
    private fun access():ScriptVariables=variables ?: error("当前环境未连接变量服务")
    private fun unwrap(value:Any?):Any? = when(value) { is Wrapper -> unwrap(value.unwrap());Undefined.instance -> null;else -> value }
    private fun normalized(kind:VariableKind,value:Any?):Any? {
        val raw=unwrap(value)
        if(kind==VariableKind.OBJECT)return raw
        if(kind==VariableKind.DICTIONARY)return if(raw==null)null else DictionaryInputs.encode(raw)
        if(raw is NativeArray) { require(kind.list);return (0 until raw.length.toInt()).map { unwrap(raw.get(it,raw)).let{v->if(v is CharSequence)v.toString()else v} } }
        return if(raw is CharSequence)raw.toString()else raw
    }
    private fun get(local:Boolean,name:String):Any? {
        val a=access();val c=a.registry.cell(a.scope(local),name) ?: error("变量不存在：$name")
        return if(VariableInvocation.current()?.language==Language.JS)c.javascriptValue()else c.value
    }
    private fun create(local:Boolean,name:String,type:String,value:Any?,borrowed:Boolean=false,cleanup:Any?=null) {
        val a=access();val kind=VariableKind.parse(type)
        a.registry.create(a.scope(local),name,kind,normalized(kind,value),borrowed,cleaner(cleanup))
    }
    private fun set(local:Boolean,name:String,value:Any?,borrowed:Boolean=false,cleanup:Any?=null) {
        val a=access();val scope=a.scope(local);val kind=VariableKind.of((a.registry.cell(scope,name) ?: error("变量不存在：$name")).definition)
        a.registry.set(scope,name,normalized(kind,value),borrowed,cleaner(cleanup),kind)
    }
    protected fun cleaner(value:Any?):((Any)->Unit)? {
        val callback=unwrap(value) ?: return null
        val origin=VariableInvocation.current() ?: error("清理函数必须在指令中登记")
        require(callback is Function || callback is java.util.function.Consumer<*> || callback is Runnable) { "清理函数需要 JS 函数、Consumer 或 Runnable" }
        // Capture only identity, never the original run's token/event/logs.
        val owner=origin.owner;val user=origin.user
        return { objectValue ->
            val token=RunToken().apply{deadlineNanos=System.nanoTime()+5_000_000_000L}
            VariableInvocation.enter(VariableInvocation.Frame(owner,user,token,Language.JS)) {
                when(callback) {
                    is Function -> SavedJsCalls.call(callback,null,arrayOf(objectValue),token)
                    is Runnable -> callback.run()
                    else -> { @Suppress("UNCHECKED_CAST") (callback as java.util.function.Consumer<Any>).accept(objectValue) }
                }
            }
        }
    }
    open fun getGlobalVar(name:String):Any?=get(false,name)
    open fun getCommandParam(name:String):Any?=get(true,name)
    @JvmOverloads open fun createGlobalVar(name:String,type:String,value:Any?=null)=create(false,name,type,value)
    @JvmOverloads open fun createCommandParam(name:String,type:String,value:Any?=null)=create(true,name,type,value)
    open fun setGlobalVar(name:String,value:Any?)=set(false,name,value)
    open fun setCommandParam(name:String,value:Any?)=set(true,name,value)
    @JvmOverloads open fun setGlobalObject(name:String,value:Any?,cleanup:Any?=null)=set(false,name,value,false,cleanup)
    @JvmOverloads open fun setCommandObject(name:String,value:Any?,cleanup:Any?=null)=set(true,name,value,false,cleanup)
    open fun borrowGlobalObject(name:String,value:Any?)=set(false,name,value,true)
    open fun borrowCommandObject(name:String,value:Any?)=set(true,name,value,true)
    open fun hasGlobalVar(name:String)=access().let{it.registry.cell(it.scope(false),name)!=null}
    open fun hasCommandParam(name:String)=access().let{it.registry.cell(it.scope(true),name)!=null}
    open fun isGlobalVarSet(name:String)=access().let{it.registry.cell(it.scope(false),name)?.definition?.isSet==true}
    open fun isCommandParamSet(name:String)=access().let{it.registry.cell(it.scope(true),name)?.definition?.isSet==true}
    open fun clearGlobalVar(name:String) { access().let{it.registry.clear(it.scope(false),name)} }
    open fun clearCommandParam(name:String) { access().let{it.registry.clear(it.scope(true),name)} }
    open fun deleteGlobalVar(name:String)=access().let{it.registry.delete(it.scope(false),name)}
    open fun deleteCommandParam(name:String)=access().let{it.registry.delete(it.scope(true),name)}
    open fun listGlobalVarNames()=access().let{it.registry.names(it.scope(false))}
    open fun listCommandParamNames()=access().let{it.registry.names(it.scope(true))}
    open fun describeGlobalVar(name:String)=access().let{it.registry.info(it.scope(false),name)}
    open fun describeCommandParam(name:String)=access().let{it.registry.info(it.scope(true),name)}
    @JvmOverloads open fun compareGlobalVar(name:String,op:String,expected:Any?=null)=access().let{it.registry.compare(it.scope(false),name,op,if(it.registry.cell(it.scope(false),name)?.definition?.type==VariableType.DICTIONARY)DictionaryInputs.encode(expected)else unwrap(expected))}
    @JvmOverloads open fun compareCommandParam(name:String,op:String,expected:Any?=null)=access().let{it.registry.compare(it.scope(true),name,op,if(it.registry.cell(it.scope(true),name)?.definition?.type==VariableType.DICTIONARY)DictionaryInputs.encode(expected)else unwrap(expected))}
    @JvmOverloads open fun updateGlobalVar(name:String,op:String,value:Any?=null) { access().let{it.registry.modify(it.scope(false),name,op,if(it.registry.cell(it.scope(false),name)?.definition?.type==VariableType.DICTIONARY && value!=null)DictionaryInputs.encode(value)else unwrap(value))} }
    @JvmOverloads open fun updateCommandParam(name:String,op:String,value:Any?=null) { access().let{it.registry.modify(it.scope(true),name,op,if(it.registry.cell(it.scope(true),name)?.definition?.type==VariableType.DICTIONARY && value!=null)DictionaryInputs.encode(value)else unwrap(value))} }
    open fun readCommandParam(name:String):Any?=access().let { val c=it.registry.cell(it.scope(true),name) ?: error("参数不存在：$name");if(c.definition.type==VariableType.DICTIONARY)get(true,name)else if(c.definition.type==VariableType.OBJECT)c.value else c.definition.value() }
    protected open fun dictionary(local:Boolean,name:String):DictionaryValue?=access().let{it.registry.dictionary(it.scope(local),name).definition.dictionary}
    protected open fun dictionaryEntry(local:Boolean,name:String,key:String):DictionaryValue?=access().let{it.registry.dictionaryEntry(it.scope(local),name,key)}
    protected open fun dictionarySet(local:Boolean,name:String,value:Any?) {
        access().let{it.registry.set(it.scope(local),name,if(value==null)null else DictionaryInputs.encode(value),expectedKind=VariableKind.DICTIONARY)}
    }
    protected open fun dictionaryPut(local:Boolean,name:String,key:String,value:Any?,objectOnly:Boolean=false,borrowed:Boolean=false,cleanup:Any?=null) {
        val node=if(objectOnly)DictionaryValues.objectValue(unwrap(value))else DictionaryInputs.encode(value)
        access().let{it.registry.setDictionaryEntry(it.scope(local),name,key,node,borrowed=borrowed,cleanup=cleaner(cleanup))}
    }
    protected open fun dictionaryRemove(local:Boolean,name:String,key:String)=access().let{it.registry.removeDictionaryEntry(it.scope(local),name,key)}
    protected open fun dictionaryKeys(local:Boolean,name:String)=dictionary(local,name)?.keys() ?: emptyList()
    protected open fun dictionarySize(local:Boolean,name:String)=dictionary(local,name)?.entries?.size ?: 0
    protected open fun dictionaryClear(local:Boolean,name:String) {access().let{it.registry.clearDictionary(it.scope(local),name)}}
    protected open fun dictionaryCompare(local:Boolean,name:String,key:String,op:String,value:Any?):Boolean {
        val node=dictionaryEntry(local,name,key)
        val expected=if(node?.kind==DictionaryKind.OBJECT || op in listOf("Contains","DoesNotContain") && node?.kind!=DictionaryKind.LIST)unwrap(value) else DictionaryInputs.encode(value)
        return DictionaryValues.compare(node,op,expected)
    }
    protected open fun dictionaryRead(node:DictionaryValue?)=node?.let{DictionaryValues.decode(it,VariableInvocation.current()?.language==Language.JS)}
    open fun asDictionaryObject(value:Any?):DictionaryValue=DictionaryValues.objectValue(unwrap(value))
    open fun getGlobalDictionary(name:String):Any?=dictionaryRead(dictionary(false,name))
    open fun setGlobalDictionary(name:String,value:Any?)=dictionarySet(false,name,value)
    open fun getGlobalDictionaryValue(name:String,key:String):Any?=dictionaryRead(dictionaryEntry(false,name,key))
    open fun setGlobalDictionaryValue(name:String,key:String,value:Any?)=dictionaryPut(false,name,key,value)
    open fun removeGlobalDictionaryValue(name:String,key:String)=dictionaryRemove(false,name,key)
    open fun hasGlobalDictionaryKey(name:String,key:String)=dictionaryEntry(false,name,key)!=null
    open fun isGlobalDictionaryValueSet(name:String,key:String)=dictionaryEntry(false,name,key)?.isSet==true
    open fun listGlobalDictionaryKeys(name:String)=dictionaryKeys(false,name)
    open fun sizeGlobalDictionary(name:String)=dictionarySize(false,name)
    open fun clearGlobalDictionary(name:String)=dictionaryClear(false,name)
    @JvmOverloads open fun compareGlobalDictionaryValue(name:String,key:String,op:String,expected:Any?=null)=dictionaryCompare(false,name,key,op,expected)
    @JvmOverloads open fun setGlobalDictionaryObject(name:String,key:String,value:Any?,cleanup:Any?=null)=dictionaryPut(false,name,key,value,true,false,cleanup)
    open fun borrowGlobalDictionaryObject(name:String,key:String,value:Any?)=dictionaryPut(false,name,key,value,true,true)
    open fun getCommandDictionary(name:String):Any?=dictionaryRead(dictionary(true,name))
    open fun setCommandDictionary(name:String,value:Any?)=dictionarySet(true,name,value)
    open fun getCommandDictionaryValue(name:String,key:String):Any?=dictionaryRead(dictionaryEntry(true,name,key))
    open fun setCommandDictionaryValue(name:String,key:String,value:Any?)=dictionaryPut(true,name,key,value)
    open fun removeCommandDictionaryValue(name:String,key:String)=dictionaryRemove(true,name,key)
    open fun hasCommandDictionaryKey(name:String,key:String)=dictionaryEntry(true,name,key)!=null
    open fun isCommandDictionaryValueSet(name:String,key:String)=dictionaryEntry(true,name,key)?.isSet==true
    open fun listCommandDictionaryKeys(name:String)=dictionaryKeys(true,name)
    open fun sizeCommandDictionary(name:String)=dictionarySize(true,name)
    open fun clearCommandDictionary(name:String)=dictionaryClear(true,name)
    @JvmOverloads open fun compareCommandDictionaryValue(name:String,key:String,op:String,expected:Any?=null)=dictionaryCompare(true,name,key,op,expected)
    @JvmOverloads open fun setCommandDictionaryObject(name:String,key:String,value:Any?,cleanup:Any?=null)=dictionaryPut(true,name,key,value,true,false,cleanup)
    open fun borrowCommandDictionaryObject(name:String,key:String,value:Any?)=dictionaryPut(true,name,key,value,true,true)
    open fun flushVariables() { access().let{it.scope(false);it.registry.flush()} }
    @JvmOverloads open fun awaitObjectCleanup(timeoutMs:Long=5000)=access().registry.awaitCleanup(timeoutMs)
    open fun callObjectMethod(value:Any?,name:String,args:Any?):Any? {
        val target=unwrap(value) as? Scriptable ?: error("此接口用于 JS 对象；Java 对象请直接调用其方法")
        val function=ScriptableObject.getProperty(target,name) as? Function ?: error("JS 方法不存在：$name")
        return SavedJsCalls.call(function,target,arguments(args),VariableInvocation.current()?.token ?: RunToken())
    }
    open fun callFunction(value:Any?,args:Any?):Any? = SavedJsCalls.call(unwrap(value) as? Function ?: error("需要 JS 函数"),null,
        arguments(args),VariableInvocation.current()?.token ?: RunToken())
    private fun arguments(value:Any?):Array<Any?> = when(val args=unwrap(value)) {
        null -> emptyArray();is NativeArray -> (0 until args.length.toInt()).map{args.get(it,args)}.toTypedArray()
        is List<*> -> args.toTypedArray();is Array<*> -> args.map{it}.toTypedArray();else -> error("参数需要列表")
    }
}
internal object SavedJsCalls {
    private val token=ThreadLocal<RunToken>()
    private val factory=object:ContextFactory() {
        override fun makeContext()=super.makeContext().apply {
            languageVersion=Context.VERSION_ES6;setInterpretedMode(true);maximumInterpreterStackDepth=128
            wrapFactory.isJavaPrimitiveWrap=false;instructionObserverThreshold=1000
            applicationClassLoader=RhinoEngine::class.java.classLoader
        }
        override fun hasFeature(cx:Context,featureIndex:Int)=featureIndex==Context.FEATURE_ENABLE_JAVA_MAP_ACCESS||super.hasFeature(cx,featureIndex)
        override fun observeInstructionCount(cx:Context,count:Int){token.get()?.check()}
    }
    fun call(fn:Function,receiver:Scriptable?,args:Array<Any?>,run:RunToken):Any? {
        val before=token.get();token.set(run)
        val cx=factory.enterContext()
        try {
            run.check();val scope=fn.parentScope
            val invoke={RuntimeFileCalls.saved(scope,run) { fn.call(cx,scope,receiver ?: scope,args).also{run.check()} }}
            val origin=VariableInvocation.current()
            return if(origin==null)invoke()else VariableInvocation.enter(origin.copy(language=Language.JS),invoke)
        }
        finally{Context.exit();if(before==null)token.remove()else token.set(before)}
    }
}

/** Normalize Rhino containers without invoking Java-object toString or serializing instances. */
internal object DictionaryInputs {
    fun unwrap(value:Any?):Any?=when(value){is Wrapper->unwrap(value.unwrap());Undefined.instance->null;else->value}
    fun encode(value:Any?):DictionaryValue=DictionaryValues.encode(value){input->
        when(val raw=unwrap(input)) {
            is NativeArray->{require(raw.length<=DictionaryValues.MAX_NODES);(0 until raw.length.toInt()).map{raw.get(it,raw).let{v->if(v===Scriptable.NOT_FOUND)null else v}}}
            is NativeObject->if(raw.prototype!==ScriptableObject.getObjectPrototype(raw))DictionaryValues.objectValue(raw)else raw.ids.associate{id->
                val key=when(id){is String->id;is Number->id.toString();else->error("字典键必须是 String")}
                key to if(id is Number)raw.get(id.toInt(),raw)else raw.get(key,raw)
            }
            else->raw
        }
    }
}
