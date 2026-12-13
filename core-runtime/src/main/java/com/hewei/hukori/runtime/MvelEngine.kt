package com.hewei.hukori.runtime

import org.mvel2.MVEL
import org.mvel2.ParserContext
import org.mvel2.optimizers.HukoriMemberAccess
import org.mvel2.optimizers.OptimizerFactory
import org.mvel2.optimizers.impl.refl.ReflectiveAccessorOptimizer
import java.io.Serializable
import java.util.concurrent.locks.ReentrantLock

private fun compileMvel(source: String, loader: ClassLoader, members: HukoriMemberAccess.Provider?): Serializable =
    OptimizerFactory.withOptimizer(ReflectiveAccessorOptimizer::class.java).use {
        HukoriMemberAccess.enter(members).use {
            MVEL.compileExpression(source, ParserContext().apply { parserConfiguration.classLoader = loader })
        }
    }

/** The AST owns mutable caches. Independent slots preserve concurrency without sharing them. */
internal class MvelProgram(
    source: String, loader: ClassLoader, private val capacity: Int = 8,
    private val sharedBindings: Boolean = false,
    private val members: HukoriMemberAccess.Provider? = null,
    initialExpression: Serializable? = null
) : AutoCloseable {
    private class Slot(val expression: Serializable) {
        val lock = ReentrantLock()
        @Volatile var threadId = 0L
    }
    private val compileExpression = { compileMvel(source, loader, members) }
    private val initial = initialExpression ?: compileExpression()
    private val literal = initial as? org.mvel2.compiler.ExecutableLiteral
    val isLiteral get() = literal != null
    val constantValue get() = checkNotNull(literal).literal
    private val makeSlot = { Slot(compileExpression()) }
    private val allocation = ReentrantLock()
    @Volatile private var expressions = if (literal == null) arrayOf(Slot(initial)) else emptyArray()

    private fun acquire(token:RunToken): Slot {
        val thread = Thread.currentThread().id
        // Preserve each caller's warmed AST. No pool monitor on the steady path.
        expressions.firstOrNull {
            it.threadId == thread && !it.lock.isHeldByCurrentThread && it.lock.tryLock()
        }?.let { return it }
        val selected = token.withExecutionLock(allocation) {
            expressions.firstOrNull {
                (it.threadId == thread || it.threadId == 0L) && !it.lock.isHeldByCurrentThread && it.lock.tryLock()
            // Coroutine workers may change between sequential invocations. Reuse an
            // idle warmed program before compiling another; grow only for actual overlap.
            } ?: expressions.firstOrNull { !it.lock.isHeldByCurrentThread && it.lock.tryLock() }
                ?: if (expressions.size < capacity) {
                    makeSlot().also { it.lock.lock(); expressions = expressions + it }
                } else expressions.firstOrNull { !it.lock.isHeldByCurrentThread }
                ?: makeSlot().also { it.lock.lock() } // Recursion never reuses a live AST.
        }
        if (!selected.lock.isHeldByCurrentThread) token.interruptibleWait {
            if(!selected.lock.tryLock(token.remainingWaitNanos(),java.util.concurrent.TimeUnit.NANOSECONDS))throw DeadlineExceeded()
        }
        selected.threadId = thread
        return selected
    }
    fun execute(bindings: Map<String, Any?>, token: RunToken): Any? {
        token.check()
        // Only MVEL's own immutable literal classification qualifies. Mutable list
        // literals and expressions with bindings still execute their AST normally.
        if (literal != null) return literal.literal.also { token.check() }
        val selected = acquire(token)
        try {
            token.check()
            return OptimizerFactory.withOptimizer(ReflectiveAccessorOptimizer::class.java).use {
                HukoriMemberAccess.enter(members).use {
                    MVEL.executeExpression(selected.expression, if (sharedBindings) bindings else HashMap(bindings))
                        .also { token.check() }
                }
            }
        } finally { selected.lock.unlock() }
    }
    override fun close() {}
}

class MvelEngine @JvmOverloads constructor(
    private val optimization: ScriptOptimization = ScriptOptimization.AUTO,
    private val loader: ClassLoader = MvelEngine::class.java.classLoader!!
) : ScriptEngine, AutoCloseable {
    private val scheduling = lazy { AdaptiveScheduler() }
    private val scheduler by scheduling
    private val profiles=ScriptProfiles<ScriptProfileKey>(AdaptivePolicy().capacity)
    private val preparing = lazy { java.util.concurrent.ConcurrentHashMap.newKeySet<PreparedMvel>() }
    private val prepared by preparing
    @Volatile private var closed=false
    @Synchronized fun prepare(source:String):PreparedScript {
        check(!closed)
        return PreparedMvel(source,false).also { prepared.add(it) }
    }
    @Synchronized internal fun prepareShared(source:String):PreparedScript {
        check(!closed)
        return PreparedMvel(source,true).also { prepared.add(it) }
    }
    private class Variant(
        private val program:MvelProgram,
        override val mode:String,
        override val bytes:Long=0
    ):ScriptVariant {
        override fun execute(bindings:Map<String,Any?>,token:RunToken):Any? {
            return program.execute(bindings,token)
        }
    }
    private fun profile(source:String, sharedBindings:Boolean=false):ProfiledScript {
        val members=if (optimization == ScriptOptimization.AUTO) MvelMembers(loader) else null
        val expression=compileMvel(source,loader,members)
        if (expression is org.mvel2.compiler.ExecutableLiteral) return LiteralScript(source,expression.literal)
        val program=MvelProgram(source,loader,8,sharedBindings,members,expression)
        val safe=Variant(program,"reflective")
        val compile: (() -> ScriptVariant?)? = if(members==null) null else {
            {
                val compiled=members.compile()
                // Compilation consumes metadata only. Candidate ASTs have never seen user bindings.
                if (compiled==null) null else Variant(MvelProgram(source,loader,8,sharedBindings,compiled),
                    if(isAndroidRuntime())"mvel-dex" else "mvel-bytecode",compiled.bytes)
            }
        }
        return AdaptiveScript(source,safe,scheduler,compile,ready={members?.hasCandidates()==true})
    }
    private inner class PreparedMvel(private val source:String,private val sharedBindings:Boolean):PreparedScript {
        // Validate once at registration, then transfer that AST to exactly one binding shape.
        private var initial:ProfiledScript? = profile(source,sharedBindings)
        // The compiled literal has no binding dependency. Other scripts retain only
        // the last name/type shape, never caller values or a possibly evicted profile.
        private val bindingIndependent = initial is LiteralScript
        private var lastKey:ScriptProfileKey? = null
        private var released=false
        override fun execute(bindings:Map<String,Any?>,token:RunToken):Any? {
            token.check()
            val script = synchronized(this) {
                if (released) null else {
                    val previous=lastKey
                    val key=if(previous!=null && (bindingIndependent || matchesShape(previous.shape,bindings)))previous
                        else ScriptProfileKey(source,if(bindingIndependent)emptyList()else bindingShape(bindings),this).also { lastKey=it }
                    profiles.obtain(key) {
                        val script = initial ?: profile(source,sharedBindings)
                        initial = null
                        script
                    }
                }
            }
            // A rule may already hold this handle when reload retires it. Complete that call safely.
            return if (script != null) script.execute(bindings,token)
                else MvelProgram(source,loader,1,sharedBindings).execute(bindings,token)
        }
        private fun matchesShape(shape:List<Pair<String,Class<*>?>>,bindings:Map<String,Any?>):Boolean {
            if(shape.size!=bindings.size)return false
            return shape.all { (name,type) ->
                val value=bindings[name]
                value?.javaClass===type && (value!=null || bindings.containsKey(name))
            }
        }
        @Synchronized override fun close(){released=true;lastKey=null;initial?.close();initial=null;profiles.remove{it.owner===this};prepared.remove(this)}
    }
    override fun evaluate(source:String,bindings:Map<String,Any?>,token:RunToken):Any? {
        check(!closed);token.check()
        return profiles.obtain(ScriptProfileKey(source,bindingShape(bindings))){profile(source)}.execute(bindings,token)
    }
    fun diagnostics():List<ScriptPerformance> = profiles.snapshots()
    @Synchronized override fun close(){
        closed=true
        if(preparing.isInitialized())prepared.toList().forEach { it.close() }
        profiles.close()
        if(scheduling.isInitialized())scheduler.close()
    }
}

internal fun scriptDigest(source:String):String {
    val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
    val hex = "0123456789abcdef"
    return CharArray(bytes.size * 2) { index ->
        val byte = bytes[index / 2].toInt() and 255
        hex[if (index % 2 == 0) byte ushr 4 else byte and 15]
    }.concatToString()
}
