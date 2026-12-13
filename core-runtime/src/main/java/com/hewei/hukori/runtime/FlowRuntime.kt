package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.util.IdentityHashMap
import java.util.Collections

internal class PreparedFlow(node: ScriptNode) {
    val isIf=FlowCapabilities.providerOf(node)==FlowCapabilities.IF
    val isApplicationSet=FlowCapabilities.providerOf(node)==FlowCapabilities.APPLICATION_SET
    val spec=FlowCapabilities.parse(node).also { FlowCapabilities.validate(node,it) }
    val branches=spec.branches.filter { it.enabled }
    val groups=HashMap<String,List<FlowCondition>>()
    init {
        fun prepare(g:FlowCondition):Boolean {
            g.node?.let { return it.enabled }
            val active=g.children.filter(::prepare);groups[g.id]=active;return active.isNotEmpty()
        }
        branches.forEach{prepare(it.condition)}
    }
    val patterns=branches.mapNotNull { b ->
        val value=b.match.value
        if(!isIf && spec.mode==FlowMode.VALUE && b.match.operator in setOf(FlowOperator.REGEX_CONTAINS,FlowOperator.REGEX_FULL) && value is JsonPrimitive && value.isString && !InputReferences.mayReference(value.content)) b.id to Regex(value.content) else null
    }.toMap()
    val index:Map<Any?,List<FlowBranch>>? = if(!isIf && spec.mode==FlowMode.VALUE && branches.all { it.match.operator==FlowOperator.EQUAL && !dynamic(it.match.value) })
        branches.groupBy { FlowValues.key(FlowValues.plain(it.match.value)) } else null
    suspend fun dispatch(value:Any?,condition:suspend (FlowBranch)->Boolean,match:(FlowBranch,Any?)->Boolean,
        block:suspend (FlowBlock,String)->Unit,check:()->Unit):Map<String,Any> {
        val selected=index?.get(FlowValues.key(value)) ?: if(index!=null)emptyList()else branches
        val matched=ArrayList<String>()
        for(branch in selected) {
            check()
            val hit=if(index!=null)true else if(isIf || spec.mode==FlowMode.CONDITIONS)condition(branch)else match(branch,value)
            if(hit) {
                matched+=branch.id;block(branch.block,branch.id)
                if(isIf || spec.policy==FlowPolicy.FIRST || branch.stopAfterMatch)break
            }
        }
        val fallback=matched.isEmpty() && spec.fallback!=null
        if(fallback)block(requireNotNull(spec.fallback),"default")
        return mapOf("matched" to matched.isNotEmpty(),"branchIds" to matched,"defaultExecuted" to fallback)
    }
    private fun dynamic(value:JsonElement):Boolean=when(value) {
        is JsonPrimitive -> value.isString && InputReferences.mayReference(value.content)
        is JsonArray -> value.any(::dynamic)
        is JsonObject -> value.values.any(::dynamic)
    }
}

/** Data-only snapshots are isolated; system handles and facades are installed separately. */
internal object FlowSnapshot {
    val borrowed=setOf("context","hukori","shortx","console","__hukori_locals", EventConditionWaiter.SAMPLES, ObservedCells.KEY, "__hukori_wait_evaluation")
    class Budget {
        private var values=0L
        private var bytes=0L
        @Synchronized fun charge(count:Int,size:Long) {
            require(values+count<=100_000 && bytes+size<=4*1024*1024) { "本次执行并发快照超过 100000 项或 4 MiB" }
            values+=count;bytes+=size
        }
    }
    fun data(bindings:Map<String,Any?>,budget:Budget?=null,retainedCopies:Int=1):Map<String,Any?> {
        require(retainedCopies in 1..65)
        var count=0
        var bytes=0L
        val visiting=IdentityHashMap<Any,Boolean>()
        fun size(amount: Long) {
            bytes += amount
            require(bytes <= 4*1024*1024) { "并发快照超过 4 MiB" }
        }
        fun copy(value:Any?,depth:Int):Any? {
            require(depth<=32 && ++count<=100_000) { "并发快照超过大小或深度限制" }
            size(16 + when(value) {
                is String -> value.length.toLong()*2
                is java.math.BigInteger -> value.bitLength().toLong()/8+1
                is java.math.BigDecimal -> value.unscaledValue().bitLength().toLong()/8+1
                else -> 0
            })
            return when(value) {
                null,is String,is Boolean,is Byte,is Short,is Int,is Long,is Float,is Double,is java.math.BigInteger,is java.math.BigDecimal -> value
                is JsonElement -> copy(CapabilityRules.plain(value),depth+1)
                is Map<*,*> -> {
                    require(visiting.put(value,true)==null) { "并发输入不能包含循环引用" }
                    try { Collections.unmodifiableMap(value.entries.associate { (k,v)->require(k is String);size(k.length.toLong()*2);k to copy(v,depth+1) }) } finally { visiting.remove(value) }
                }
                is List<*> -> {
                    require(visiting.put(value,true)==null) { "并发输入不能包含循环引用" }
                    try { Collections.unmodifiableList(value.map { copy(it,depth+1) }) } finally { visiting.remove(value) }
                }
                else -> error("并发输入含无法隔离的活对象 ${value.javaClass.name}，请使用顺序执行")
            }
        }
        return bindings.filterKeys { it !in borrowed && !it.startsWith("localVarOf$") }.mapValues { size(it.key.length.toLong()*2);copy(it.value,0) }.also { budget?.charge(count*retainedCopies,bytes*retainedCopies) }
    }
    fun locals(registry:VariableRegistry, observed:Map<String,VariableValue?> = emptyMap()):Map<String,VariableValue> =
        registry.values(registry.global).let { current ->
            if(observed.isEmpty())current else current.toMutableMap().apply {
                observed.forEach { (name,value) -> if(value==null)remove(name) else put(name,value) }
            }
        }.also { values ->
        values.values.forEach { require(it.type!=VariableType.OBJECT || !it.isSet) { "并发局部变量不能包含活对象" };it.dictionary?.let(DictionaryValues::requireData) }
    }
}

internal class FlowBindings : LinkedHashMap<String,Any?>() {
    val writes=LinkedHashSet<String>()
    var tracking=false
    override fun put(key:String,value:Any?):Any? { if(tracking)writes+=key;return super.put(key,value) }
    override fun putAll(from:Map<out String,Any?>) { from.forEach { (k,v)->put(k,v) } }
}
