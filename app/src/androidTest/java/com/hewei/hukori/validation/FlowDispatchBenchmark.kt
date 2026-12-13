package com.hewei.hukori.validation

import android.content.Context
import android.content.ContextWrapper
import com.hewei.hukori.model.*
import dalvik.system.PathClassLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Proxy
import kotlin.coroutines.*

/** Pure original actor fixture. Does not load a service or attach to any other process. */
object FlowDispatchBenchmark {
    fun run(context:Context,source:File):JSONObject {
        val digest=java.security.MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input->val bytes=ByteArray(65536);while(true){val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n)} }
        require(digest.digest().joinToString(""){"%02x".format(it)}=="1cdcf11dd2679e370af2206684e610d400452a6ffd83fca1ceacf96ca06aea4f") { "Unexpected ShortX sample" }
        val target=File(context.codeCacheDir,"hukori-flow-shortx.apk")
        if(!target.exists()) target.outputStream().use { out->check(target.setReadOnly());source.inputStream().use { it.copyTo(out) } }
        val loader=PathClassLoader(target.path,ClassLoader.getSystemClassLoader())
        fun type(name:String)=loader.loadClass(name)
        fun ob(name:String)=type("fwpszgn.zdlham.$name")
        fun build(value:Any)=value.javaClass.getMethod("build").invoke(value)
        val any=type("com.google.protobuf.Any")
        val message=type("com.google.protobuf.Message")
        val pack=any.getMethod("pack",message)
        fun pack(value:Any)=pack.invoke(null,value)
        fun builder(name:String)=type("tornaco.apps.shortx.core.proto.action.$name").getMethod("newBuilder").invoke(null)
        fun proxy(name:String,callback:(String,Array<out Any?>?)->Any?)=Proxy.newProxyInstance(loader,arrayOf(ob(name))){_,m,args->callback(m.name,args)}
        var decision=0;var selected=-1;var effects=0
        val eval=proxy("nf") { name,_->if(name=="OooO0Oo")decision++==selected else "HukoriConditionFixture" }
        val evaluateContext=type("tornaco.apps.shortx.core.proto.rule.EvaluateContext").getMethod("getDefaultInstance").invoke(null)
        val child=pack(build(builder("NoAction")))
        val success=ob("o00OoOo0").getConstructor(String::class.java,any,String::class.java,evaluateContext.javaClass).newInstance("noop",child,"",evaluateContext)
        val recurse=proxy("F40") { name,_->if(name=="OooOo00"){effects++;success}else "HukoriActionFixture" }
        val shortContext=proxy("VX1") { _,_->"HukoriEmptyContext" }
        val data=ob("gi").getConstructor(Map::class.java).newInstance(linkedMapOf<String,Any?>())
        val locals=ob("LK0").getConstructor().newInstance()
        val uc0=ob("uc0")
        val constructor=uc0.getConstructor(Context::class.java,Context::class.java,ob("VX1"),evaluateContext.javaClass,any,ob("gi"),ob("LK0"),List::class.java,ob("F40"),ob("nf"),ob("WR"))
        val actor=ob("Zh2").getField("OooO00o").get(null)
        val invoke=actor.javaClass.getMethod("OooO0Oo",uc0,ob("vj"))
        val trueProto=type("tornaco.apps.shortx.core.proto.condition.True").getMethod("getDefaultInstance").invoke(null)
        val caseClass=type("tornaco.apps.shortx.core.proto.action.SwitchCase_Case")
        val programClass=Class.forName("com.hewei.hukori.runtime.PreparedFlow")
        val programCtor=programClass.getDeclaredConstructor(ScriptNode::class.java).apply{isAccessible=true}
        val dispatch=programClass.declaredMethods.first { it.name=="dispatch" }.apply{isAccessible=true}
        val continuation=object:Continuation<Any?> {override val context=EmptyCoroutineContext;override fun resumeWith(result:Result<Any?>){error("unexpected suspension")}}
        val ownCondition:suspend (FlowBranch)->Boolean={decision++==selected}
        val ownMatch:(FlowBranch,Any?)->Boolean={_,_->false}
        val ownBlock:suspend (FlowBlock,String)->Unit={_,_->effects++}
        val checkpoint:()->Unit={}
        val noop=ScriptNode(language=Language.MVEL,source="0")
        val rows=JSONArray()
        fun metrics(values:LongArray):JSONObject {values.sort();return JSONObject().put("p50_ns",values[values.size/2]).put("p95_ns",values[(values.size*.95).toInt()]).put("p99_ns",values[(values.size*.99).toInt()])}
        for(count in listOf(1,8,32,64)) {
            val legacyBuilder=builder("SwitchCase")
            repeat(count) {
                val b=builder("SwitchCase_Case")
                b.javaClass.getMethod("setIsBreak",Boolean::class.javaPrimitiveType).invoke(b,true)
                b.javaClass.getMethod("addCase",any).invoke(b,pack(trueProto))
                b.javaClass.getMethod("addAction",any).invoke(b,child)
                legacyBuilder.javaClass.getMethod("addCase",caseClass).invoke(legacyBuilder,build(b))
            }
            val default=builder("SwitchCase_Default")
            default.javaClass.getMethod("addDefaultAction",any).invoke(default,child)
            legacyBuilder.javaClass.getMethod("setDeft",type("tornaco.apps.shortx.core.proto.action.SwitchCase_Default")).invoke(legacyBuilder,build(default))
            val fake=ContextWrapper(null)
            val parameters=constructor.newInstance(fake,fake,shortContext,evaluateContext,pack(build(legacyBuilder)),data,locals,emptyList<Any>(),recurse,eval,null)
            val branches=List(count) { FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),block=FlowBlock(listOf(NodeTree.newInstance(noop)))) }
            val node=ScriptNode(provider=FlowCapabilities.SWITCH,configuration=FlowCapabilities.config(FlowSpec(branches=branches,fallback=FlowBlock(listOf(noop)))))
            val program=programCtor.newInstance(node)
            val blocking=ob("L61").getMethod("Oooooo",ob("B40"))
            val legacyThunk=proxy("B40") { name,args->if(name=="OooOoOO")invoke.invoke(actor,parameters,args!![1]) else "HukoriOriginalBlock" }
            val ownThunk=proxy("B40") { name,_->if(name=="OooOoOO")dispatch.invoke(program,null,ownCondition,ownMatch,ownBlock,checkpoint,continuation) else "HukoriOwnBlock" }
            fun legacy(){decision=0;effects=0;blocking.invoke(null,legacyThunk);check(effects==1)}
            fun own(){decision=0;effects=0;blocking.invoke(null,ownThunk);check(effects==1)}
            for(position in listOf(0,count/2,count-1,-1).distinct()) {
                selected=position
                repeat(500){legacy();own()}
                val original=LongArray(10_000);val improved=LongArray(10_000)
                repeat(5){round->repeat(2000){offset->val index=round*2000+offset
                    fun old(){val start=System.nanoTime();legacy();original[index]=System.nanoTime()-start}
                    fun new(){val start=System.nanoTime();own();improved[index]=System.nanoTime()-start}
                    if(round%2==0){old();new()}else{new();old()}
                }}
                fun counters(run:()->Unit):JSONObject {
                    val allocated=android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
                    val cpu=android.os.Debug.threadCpuTimeNanos()
                    repeat(1000){run()}
                    val result=JSONObject().put("calls",1000).put("thread_cpu_ns",android.os.Debug.threadCpuTimeNanos()-cpu)
                    val after=android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
                    if(allocated!=null && after!=null)result.put("process_allocated_bytes",after-allocated)
                    return result
                }
                val oldCounters=counters(::legacy);val newCounters=counters(::own)
                rows.put(JSONObject().put("cases",count).put("position",position).put("samples",10_000)
                    .put("shortx",metrics(original).put("counters",oldCounters)).put("hukori",metrics(improved).put("counters",newCounters)))
            }
        }
        return JSONObject().put("shortx_version",1507637).put("scope","pure original actor and production prepared dispatcher, fixed synchronous callbacks; includes the same original blocking bridge plus reflection/proxy fixture overhead; not whole-app latency").put("rows",rows)
    }
}
