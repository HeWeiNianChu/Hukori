package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/** ShortX 2.0-prc API101 parameter semantics. Object references never leave this callback. */
class HukoriHookParam(val method:Method,val thisObject:Any?,val args:Array<Any?>,
    initialResult:Any?,initialThrowable:Throwable?,val isBefore:Boolean) {
    var result:Any?=initialResult;private set
    var throwable:Throwable?=initialThrowable;private set
    var resultChanged=false;private set
    var throwableChanged=false;private set
    var skipOriginal=false;private set
    fun getMethodOrNull():Method=method
    fun setResult(value:Any?){result=value;resultChanged=true}
    fun setThrowable(value:Throwable?){throwable=value;throwableChanged=true}
    fun returnAndSkip(value:Any?){setResult(value);skipOriginal=true}
    fun throwAndSkip(value:Throwable){setThrowable(value);skipOriginal=true}
    internal fun validArguments()=args.size==method.parameterTypes.size && args.zip(method.parameterTypes).all{(v,t)->assignable(t,v)}
    internal fun validResult()=throwable!=null||assignable(method.returnType,result)
    private fun assignable(type:Class<*>,value:Any?):Boolean {
        if(type==Void.TYPE)return value==null
        if(value==null)return !type.isPrimitive
        val expected=when(type){java.lang.Boolean.TYPE->java.lang.Boolean::class.java;java.lang.Byte.TYPE->java.lang.Byte::class.java
            java.lang.Short.TYPE->java.lang.Short::class.java;java.lang.Character.TYPE->java.lang.Character::class.java
            java.lang.Integer.TYPE->java.lang.Integer::class.java;java.lang.Long.TYPE->java.lang.Long::class.java
            java.lang.Float.TYPE->java.lang.Float::class.java;java.lang.Double.TYPE->java.lang.Double::class.java;else->type}
        return expected.isInstance(value)
    }
}

class PreparedHookMutation(val owner:HookOwner,loader:ClassLoader,private val report:(String,Throwable)->Unit,private val api:((RunToken)->HukoriVariablesApi)?,private val user:()->Long) : AutoCloseable {
    constructor(owner:HookOwner,loader:ClassLoader,report:(String,Throwable)->Unit):this(owner,loader,report,null,{0})
    private val disabled=AtomicBoolean()
    private val engine=MvelEngine(loader=loader)
    private val expressions=try {
        owner.spec.expressions.map { it.contextKey to engine.prepareShared(it.expressionMVEL) }
    } catch(error:Throwable){engine.close();throw error}
    fun evaluate(param:HukoriHookParam,helper:Any):Map<String,String> {
        if(disabled.get())return emptyMap()
        val began=System.nanoTime();val result=LinkedHashMap<String,String>()
        val bindings=hashMapOf<String,Any?>("param" to param,"helper" to helper)
        val token=RunToken().apply { if(owner.spec.callbackBudgetMs>0)deadlineNanos=began+owner.spec.callbackBudgetMs*1_000_000 }
        val facade=try{api?.invoke(token)}catch(error:Throwable){report(owner.id,error);return emptyMap()}
        if(facade!=null){bindings["hukori"]=facade;bindings["shortx"]=facade}
        for((key,expression) in expressions) {
            if(owner.spec.callbackBudgetMs>0&&System.nanoTime()-began>owner.spec.callbackBudgetMs*1_000_000){
                disabled.set(true);report(owner.id,IllegalStateException("hook_callback_budget_exceeded"));break
            }
            result[key]=try{VariableInvocation.enter(VariableInvocation.Frame(owner.commandId,user(),token,Language.MVEL)){expression.execute(bindings,token)}?.toString().orEmpty().take(2048)}
                catch(e:Throwable){report(owner.id,e);""}
        }
        if(owner.spec.callbackBudgetMs>0&&System.nanoTime()-began>owner.spec.callbackBudgetMs*1_000_000){
            disabled.set(true);report(owner.id,IllegalStateException("hook_callback_budget_exceeded"))
        }
        (facade as? HukoriScriptApi)?.detach()
        return result
    }
    fun diagnostics()=engine.diagnostics()
    // Retired method plans can still be held by a callback already in progress.
    // Closing drops optimization resources; only a budget violation disables execution.
    override fun close(){engine.close()}
}

/** Deterministic nesting: high priority then ID before; reverse order after. */
object HookMutationCall {
    fun invoke(method:Method,receiver:Any?,args:Array<Any?>,before:List<PreparedHookMutation>,after:List<PreparedHookMutation>,
        helper:Any,report:(String,Throwable)->Unit,publish:(Phase,Array<Any?>,Any?,Throwable?,Map<String,Map<String,String>>)->Unit,
        proceed:(Array<Any?>)->Any?):Any? {
        val current=args.copyOf();val contexts=LinkedHashMap<String,Map<String,String>>()
        var result:Any?=null;var failure:Throwable?=null;var skip=false
        for(plan in before) {
            val param=HukoriHookParam(method,receiver,current.copyOf(),result,failure,true)
            contexts[plan.owner.id]=plan.evaluate(param,helper)
            if(!param.validArguments() || (param.skipOriginal&&!param.validResult())) {report(plan.owner.id,IllegalArgumentException("hook_type_mismatch"));continue}
            param.args.copyInto(current)
            if(param.skipOriginal){skip=true;result=param.result;failure=param.throwable}
        }
        runCatching{publish(Phase.BEFORE,current,result,failure,contexts.toMap())}.onFailure{report("event_publish",it)}
        if(!skip)try{result=proceed(current)}catch(e:Throwable){failure=e}
        contexts.clear()
        for(plan in after) {
            val param=HukoriHookParam(method,receiver,current.copyOf(),result,failure,false)
            contexts[plan.owner.id]=plan.evaluate(param,helper)
            if(!param.validResult()){report(plan.owner.id,IllegalArgumentException("hook_type_mismatch"));continue}
            result=param.result
            if(param.throwableChanged)failure=param.throwable
        }
        runCatching{publish(Phase.AFTER,current,result,failure,contexts.toMap())}.onFailure{report("event_publish",it)}
        failure?.let{throw it};return result
    }
}
