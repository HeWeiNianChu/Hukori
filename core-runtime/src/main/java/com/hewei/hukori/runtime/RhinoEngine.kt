package com.hewei.hukori.runtime

import org.mozilla.javascript.*
import java.util.concurrent.ConcurrentHashMap

class RhinoEngine @JvmOverloads constructor(private val optimization:ScriptOptimization=ScriptOptimization.AUTO, private val files:com.hewei.hukori.files.FileManager?=null) : ScriptEngine,AutoCloseable {
    private val frozenScopes=FrozenRhinoScopes()
    private val javaMetadata=HukoriJavaMetadata.Cache()
    private val current=ThreadLocal<RunToken>()
    private val compilation=ThreadLocal<Boolean>()
    private val generated=ThreadLocal<MutableList<GeneratedClassLoader>>()
    private val scheduler=AdaptiveScheduler()
    private val profiles=ScriptProfiles<ScriptProfileKey>(scheduler.policy.capacity)
    private val prepared=ConcurrentHashMap.newKeySet<PreparedRhino>()
    @Volatile private var closed=false
    @Volatile private var capability:Boolean?=null
    private class BytecodeLoader(parent:ClassLoader):DefiningClassLoader(parent) {
        var generatedBytes=0L;private set
        override fun defineClass(name:String,data:ByteArray):Class<*> {
            val result=super.defineClass(name,data)
            generatedBytes+=data.size
            return result
        }
    }
    private val factory=object:ContextFactory(){
        override fun createClassLoader(parent:ClassLoader):GeneratedClassLoader {
            val loader=if(isAndroidRuntime())com.hewei.hukori.runtime.rhino.InMemoryAndroidClassLoader(parent) else BytecodeLoader(parent)
            generated.get()?.add(loader)
            return loader
        }
        override fun makeContext():Context=super.makeContext().apply {
            // Set the depth bound before enabling compiled mode (Rhino's setter requires this).
            setInterpretedMode(true);maximumInterpreterStackDepth=128
            setInterpretedMode(compilation.get()!=true)
            javaToJSONConverter=java.util.function.UnaryOperator { safeDisplay(it) }
            languageVersion=Context.VERSION_ES6;wrapFactory.isJavaPrimitiveWrap=false
            instructionObserverThreshold=1000
            applicationClassLoader=RhinoEngine::class.java.classLoader
        }
        override fun hasFeature(cx:Context,featureIndex:Int)=featureIndex==Context.FEATURE_ENABLE_JAVA_MAP_ACCESS||super.hasFeature(cx,featureIndex)
        override fun observeInstructionCount(cx:Context,count:Int){current.get()?.check()}
    }
    private inner class Program(val script:Script,override val mode:String,override val bytes:Long):ScriptVariant {
        override fun execute(bindings:Map<String,Any?>,token:RunToken):String {
            val previous=current.get();current.set(token)
            val cx=factory.enterContext()
            try {
                token.check()
                val scope=if(token.jsAccelerationEnabled)frozenScopes.newScope(cx,token).also { javaMetadata.associate(it) }
                    else HukoriScopeSupport.newMutableScope(cx,javaMetadata)
                RuntimeFileCalls.associate(scope,files)
                javaMetadata.enter().use {
                val facade=bindings["hukori"]?.let{Context.javaToJS(it,scope)}
                bindings.forEach{(name,value)->ScriptableObject.defineProperty(scope,name,
                    if((name=="hukori" || name=="shortx") && value===bindings["hukori"])facade else Context.javaToJS(if(value is com.hewei.hukori.model.DictionaryView)com.hewei.hukori.model.DictionaryValues.decode(value.dictionaryNode,true)else value,scope),ScriptableObject.CONST)}
                val value=RuntimeFileCalls.enter(files,token) { script.exec(cx,scope,scope) };token.check();return Context.toString(value)
                }
            }finally{Context.exit();if(previous==null)current.remove()else current.set(previous)}
        }
    }
    private fun compile(source:String,optimized:Boolean):Program {
        val loaders=ArrayList<GeneratedClassLoader>()
        compilation.set(optimized);generated.set(loaders)
        val cx=factory.enterContext()
        try {
            val old=cx.isInterpretedMode;cx.setInterpretedMode(!optimized)
            try {
                val script=cx.compileString(source,"hukori.js",1,null)
                val bytes=loaders.sumOf { when(it) {
                    is com.hewei.hukori.runtime.rhino.BaseAndroidClassLoader -> it.generatedBytes
                    is BytecodeLoader -> it.generatedBytes
                    else -> 0L
                } }
                check(!optimized || bytes > 0) { "rhino_interpreter_fallback" }
                return Program(script,if(!optimized)"interpreted" else if(isAndroidRuntime())"rhino-dex" else "rhino-bytecode",bytes)
            }finally{cx.setInterpretedMode(old)}
        }finally{Context.exit();compilation.remove();generated.remove()}
    }
    private fun canCompile():Boolean {
        capability?.let{return it}
        return synchronized(this){capability ?: run {
            val token=RunToken().apply { deadlineNanos=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5) }
            val result=try { compile("var a=[1,2,3]; var s=0; for(var i=0;i<a.length;i++)s+=a[i]; s;",true).execute(emptyMap(),token)=="6" }
                catch(error:Throwable){if(error is VirtualMachineError||error is ThreadDeath)throw error;false}
            capability=result;result
        }}
    }
    private fun profile(source:String,safe:Program):AdaptiveScript {
        val candidate:(()->ScriptVariant?)?=if(optimization==ScriptOptimization.SAFE)null else ({
            if(canCompile())compile(source,true) else null
        })
        return AdaptiveScript(source,safe,scheduler,candidate)
    }
    private inner class PreparedRhino(private val source:String):PreparedScript {
        private val program=compile(source,false)
        private var released=false
        override fun execute(bindings:Map<String,Any?>,token:RunToken):Any? {
            token.check()
            val script = synchronized(this) {
                if (released) null else profiles.obtain(ScriptProfileKey(source,bindingShape(bindings),this,token.jsAccelerationEnabled)){profile(source,program)}
            }
            return if (script != null) script.execute(bindings,token) else program.execute(bindings,token)
        }
        @Synchronized override fun close(){released=true;profiles.remove{it.owner===this};prepared.remove(this)}
    }
    @Synchronized fun prepare(source:String):PreparedScript {check(!closed);return PreparedRhino(source).also { prepared.add(it) }}
    override fun evaluate(source:String,bindings:Map<String,Any?>,token:RunToken):String {
        check(!closed);token.check()
        return profiles.obtain(ScriptProfileKey(source,bindingShape(bindings),sharedBuiltins=token.jsAccelerationEnabled)){profile(source,compile(source,false))}.execute(bindings,token) as String
    }
    /** Called before node deadlines; direct engine clients may explicitly prewarm as well. */
    fun prepareEnvironment(token:RunToken) {
        check(!closed);token.check()
        if(!token.jsAccelerationEnabled)return
        val previous=current.get();current.set(token)
        val cx=factory.enterContext()
        try { frozenScopes.prepare(cx,token) }
        catch(error:Exception) {
            if(error is java.util.concurrent.CancellationException || error is DeadlineExceeded)throw error
            throw IllegalStateException("JavaScript 加速环境初始化失败：${error.message}",error)
        }
        finally { Context.exit();if(previous==null)current.remove()else current.set(previous) }
    }
    fun diagnostics():List<ScriptPerformance> = profiles.snapshots()
    @Synchronized override fun close(){closed=true;prepared.toList().forEach { it.close() };profiles.close();scheduler.close();frozenScopes.close();javaMetadata.close()}
}
