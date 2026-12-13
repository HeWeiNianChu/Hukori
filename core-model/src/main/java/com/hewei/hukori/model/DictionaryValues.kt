package com.hewei.hukori.model

import kotlinx.collections.immutable.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.*
import java.math.BigInteger
import java.util.IdentityHashMap

@Serializable enum class DictionaryKind { NULL, STRING, INT64, BOOLEAN, LIST, DICTIONARY, OBJECT }

/** The instance is process-local. Its declaration, never the instance, crosses the wire. */
@Serializable data class DictionaryValue(
    val kind:DictionaryKind,
    val scalar:String="",
    val items:List<DictionaryValue> = emptyList(),
    val entries:Map<String,DictionaryValue> = emptyMap(),
    val isSet:Boolean=true,
    val objectClass:String="",
    @Transient val instance:Any?=null,
) {
    @Transient @Volatile private var durableCache:DictionaryValue?=null
    @Transient @Volatile private var ordinaryCache:Any?=null
    @Transient @Volatile private var javascriptCache:Any?=null
    @Transient @Volatile private var metricsCache:DictionaryMetrics?=null
    @Transient @Volatile private var sortedKeys:List<String>?=null
    @Transient private var childDepths:IntArray?=null
    fun keys():List<String> {sortedKeys?.let{return it};return java.util.Collections.unmodifiableList(entries.keys.sorted()).also{sortedKeys=it}}
    internal fun metrics():DictionaryMetrics {
        metricsCache?.let{return it}
        var count=1;var bytes=112L+scalar.length*6L+objectClass.length*6L;var depth=1;
        val depths=if(kind==DictionaryKind.DICTIONARY || kind==DictionaryKind.LIST)IntArray(DictionaryValues.MAX_DEPTH+1)else null;var objects=if(kind==DictionaryKind.OBJECT && instance!=null)1 else 0
        fun add(child:DictionaryValue){val m=child.metrics();count+=m.nodes;bytes+=m.bytes;depth=maxOf(depth,m.depth+1);if(m.depth<=DictionaryValues.MAX_DEPTH)depths?.let{it[m.depth]++};objects+=m.objects}
        entries.forEach{(key,value)->bytes+=key.length*6L+16;add(value)};items.forEach(::add)
        childDepths=depths
        return DictionaryMetrics(count,bytes,depth,objects).also{metricsCache=it}
    }
    internal fun changedEntry(previous:DictionaryValue,key:String,old:DictionaryValue?,next:DictionaryValue?) {
        val base=previous.metrics();val a=old?.metrics();val b=next?.metrics()
        val depths=previous.childDepths!!.copyOf()
        if(a!=null)depths[a.depth]--
        if(b!=null)depths[b.depth]++
        childDepths=depths
        metricsCache=DictionaryMetrics(base.nodes-(a?.nodes ?: 0)+(b?.nodes ?: 0),
            base.bytes-(a?.bytes ?: 0)+(b?.bytes ?: 0)+(if(old==null) key.length*6L+16 else 0)-(if(next==null) key.length*6L+16 else 0),
            (depths.indexOfLast{it>0}+1).coerceAtLeast(1),base.objects-(a?.objects ?: 0)+(b?.objects ?: 0))
        val prior=previous.durable()
        durableCache=copy(entries=if(next==null)prior.entries.toPersistentHashMap().removing(key)else prior.entries.toPersistentHashMap().putting(key,next.durable()))
    }
    internal fun durable():DictionaryValue {
        durableCache?.let{return it}
        val next=when(kind){
            DictionaryKind.OBJECT->copy(isSet=false,instance=null)
            DictionaryKind.DICTIONARY->copy(entries=entries.mapValues{it.value.durable()}.toPersistentHashMap())
            DictionaryKind.LIST->copy(items=items.map{it.durable()}.toPersistentList())
            else->this
        }
        durableCache=next;return next
    }
    internal fun view(js:Boolean):Any? {
        if(!isSet)return null
        (if(js)javascriptCache else ordinaryCache)?.let{return it}
        val result=when(kind){
            DictionaryKind.NULL->null
            DictionaryKind.STRING->scalar
            DictionaryKind.INT64->if(js)BigInteger(scalar)else scalar.toLong()
            DictionaryKind.BOOLEAN->scalar.toBooleanStrict()
            DictionaryKind.OBJECT->instance
            DictionaryKind.LIST->DictionaryListView(this,js)
            DictionaryKind.DICTIONARY->DictionaryMapView(this,js)
        }
        if(js)javascriptCache=result else ordinaryCache=result
        return result
    }
}
internal data class DictionaryMetrics(val nodes:Int,val bytes:Long,val depth:Int,val objects:Int)

/** Views preserve typed null/unset-object nodes when passed back to the API. */
interface DictionaryView { val dictionaryNode:DictionaryValue }
class DictionaryMapView internal constructor(override val dictionaryNode:DictionaryValue,private val js:Boolean):AbstractMap<String,Any?>(),DictionaryView {
    override val size:Int get()=dictionaryNode.entries.size
    override fun get(key:String):Any?=dictionaryNode.entries[key]?.view(js)
    override fun containsKey(key:String)=dictionaryNode.entries.containsKey(key)
    override val entries:Set<Map.Entry<String,Any?>> get()=object:AbstractSet<Map.Entry<String,Any?>>() {
        override val size get()=dictionaryNode.entries.size
        override fun iterator():Iterator<Map.Entry<String,Any?>> {
            val source=dictionaryNode.entries.entries.iterator()
            return object:Iterator<Map.Entry<String,Any?>> {
                override fun hasNext()=source.hasNext()
                override fun next():Map.Entry<String,Any?> = source.next().let{entry->object:Map.Entry<String,Any?> {
                    override val key=entry.key
                    override val value get()=entry.value.view(js)
                }}
            }
        }
    }
}
class DictionaryListView internal constructor(override val dictionaryNode:DictionaryValue,private val js:Boolean):AbstractList<Any?>(),DictionaryView {
    override val size:Int get()=dictionaryNode.items.size
    override fun get(index:Int)=dictionaryNode.items[index].view(js)
}

object DictionaryValues {
    const val MAX_DEPTH=32
    const val MAX_NODES=100_000
    const val MAX_BYTES=4*1024*1024
    const val MAX_ENTRY_BYTES=160*1024
    fun validateRoot(root:DictionaryValue) {
        require(root.kind==DictionaryKind.DICTIONARY){"需要字典"};checkLimits(root)
        root.entries.values.forEach{require(it.metrics().bytes<=MAX_ENTRY_BYTES){"字典单条目超过 160 KiB 传输预算"}}
    }
    fun empty()=DictionaryValue(DictionaryKind.DICTIONARY,entries=persistentHashMapOf())
    fun objectValue(value:Any?,className:String=value?.javaClass?.name.orEmpty())=DictionaryValue(DictionaryKind.OBJECT,isSet=value!=null,objectClass=className,instance=value)
    fun encode(value:Any?,normalize:(Any?)->Any?={it}):DictionaryValue {
        val visiting=IdentityHashMap<Any,Boolean>();var nodes=0
        fun node(input:Any?,depth:Int):DictionaryValue {
            require(depth<=MAX_DEPTH && ++nodes<=MAX_NODES){"字典超过深度或节点数量限制"}
            val raw=normalize(input)
            if(raw is DictionaryView)return raw.dictionaryNode.also{checkLimits(it,depth-1)}
            if(raw is DictionaryValue)return freeze(raw).also{checkLimits(it,depth-1)}
            val container=raw is Map<*,*> || raw is List<*> || raw is Array<*>
            val identity=input ?: raw
            if(container)require(visiting.put(requireNotNull(identity),true)==null){"字典不能包含循环数据；请用 Object 保存实例"}
            try {
                return when(raw) {
                    null->DictionaryValue(DictionaryKind.NULL)
                    is String->DictionaryValue(DictionaryKind.STRING,scalar=raw)
                    is CharSequence->DictionaryValue(DictionaryKind.STRING,scalar=raw.toString())
                    is Boolean->DictionaryValue(DictionaryKind.BOOLEAN,scalar=raw.toString())
                    is Number->DictionaryValue(DictionaryKind.INT64,scalar=VariableValues.long(raw).toString())
                    is Map<*,*>->DictionaryValue(DictionaryKind.DICTIONARY,entries=raw.entries.associate{(k,v)->require(k is String){"字典键必须是 String"};VariableValues.name(k) to node(v,depth+1)}.toPersistentHashMap())
                    is List<*>->DictionaryValue(DictionaryKind.LIST,items=raw.map{node(it,depth+1)}.toPersistentList())
                    is Array<*>->DictionaryValue(DictionaryKind.LIST,items=raw.map{node(it,depth+1)}.toPersistentList())
                    else->objectValue(raw)
                }.also{checkLimits(it,depth-1)}
            } finally {if(container)visiting.remove(identity)}
        }
        return node(value,1)
    }
    fun checkLimits(node:DictionaryValue,ancestors:Int=0) {
        val m=node.metrics()
        require(m.depth+ancestors<=MAX_DEPTH && m.nodes<=MAX_NODES && m.bytes<=MAX_BYTES){"字典超过限制（32 层、100000 节点、4 MiB）"}
    }
    /** Validate and detach decoded or caller-owned collections before publishing them. */
    fun freeze(node:DictionaryValue):DictionaryValue {
        var nodes=0
        fun copy(n:DictionaryValue,depth:Int):DictionaryValue {
            require(depth<=MAX_DEPTH && ++nodes<=MAX_NODES){"字典超过深度或节点数量限制"}
            require(n.isSet || n.kind==DictionaryKind.OBJECT){"只有对象节点可未赋值"}
            require(n.kind==DictionaryKind.OBJECT || n.instance==null && n.objectClass.isEmpty())
            require(n.kind==DictionaryKind.DICTIONARY || n.entries.isEmpty())
            require(n.kind==DictionaryKind.LIST || n.items.isEmpty())
            when(n.kind) {
                DictionaryKind.INT64->n.scalar.toLong()
                DictionaryKind.BOOLEAN->n.scalar.toBooleanStrict()
                DictionaryKind.STRING->Unit
                else->require(n.scalar.isEmpty())
            }
            return when(n.kind) {
                DictionaryKind.DICTIONARY->n.copy(entries=n.entries.map{(k,v)->VariableValues.name(k) to copy(v,depth+1)}.toMap().toPersistentHashMap())
                DictionaryKind.LIST->n.copy(items=n.items.map{copy(it,depth+1)}.toPersistentList())
                else->n.copy()
            }.also{checkLimits(it,depth-1)}
        }
        return copy(node,1)
    }
    fun validate(node:DictionaryValue){freeze(node)}
    fun requireRuntime(node:DictionaryValue) {
        require(node.kind!=DictionaryKind.OBJECT || node.isSet==(node.instance!=null)){"对象节点缺少真实实例"}
        node.entries.values.forEach(::requireRuntime);node.items.forEach(::requireRuntime)
    }
    fun requireData(node:DictionaryValue) {
        require(node.kind!=DictionaryKind.OBJECT || !node.isSet && node.instance==null){"对象实例不能从数据传输写入"}
        node.entries.values.forEach(::requireData);node.items.forEach(::requireData)
    }
    fun durable(node:DictionaryValue)=node.durable()
    fun decode(node:DictionaryValue,javascript:Boolean=false)=node.view(javascript)
    fun objects(node:DictionaryValue?):Int=node?.metrics()?.objects ?: 0
    fun visitObjects(node:DictionaryValue?,visit:(Any)->Unit) {
        if(node==null || objects(node)==0)return
        if(node.kind==DictionaryKind.OBJECT)node.instance?.let(visit)
        node.entries.values.forEach{visitObjects(it,visit)};node.items.forEach{visitObjects(it,visit)}
    }
    fun put(root:DictionaryValue,key:String,value:DictionaryValue):DictionaryValue {
        require(root.kind==DictionaryKind.DICTIONARY);VariableValues.name(key);require(value.metrics().bytes<=MAX_ENTRY_BYTES){"字典单条目超过 160 KiB 传输预算"}
        return root.copy(entries=root.entries.toPersistentHashMap().putting(key,value)).also{it.changedEntry(root,key,root.entries[key],value);checkLimits(it)}
    }
    fun remove(root:DictionaryValue,key:String):DictionaryValue=root.copy(entries=root.entries.toPersistentHashMap().removing(key)).also{it.changedEntry(root,key,root.entries[key],null)}
    fun same(left:DictionaryValue,right:DictionaryValue):Boolean {
        if(left===right)return true
        if(left.kind!=right.kind || left.isSet!=right.isSet)return false
        return when(left.kind) {
            DictionaryKind.OBJECT->if(left.isSet)left.instance===right.instance else true
            DictionaryKind.DICTIONARY->left.entries.size==right.entries.size && left.entries.all{(k,v)->right.entries[k]?.let{same(v,it)}==true}
            DictionaryKind.LIST->left.items.size==right.items.size && left.items.indices.all{same(left.items[it],right.items[it])}
            else->left.scalar==right.scalar
        }
    }
    fun compare(node:DictionaryValue?,op:String,expected:Any?,assigned:Boolean=node?.isSet==true):Boolean {
        val expectedValue=if(expected is DictionaryValue && expected.kind !in listOf(DictionaryKind.DICTIONARY,DictionaryKind.LIST))decode(expected)else expected
        require(op in VariableOperations.comparisons){"未知比较操作：$op"}
        if(op=="IsExists")return node!=null
        if(op=="IsNotExists")return node==null
        if(op=="NotSet")return node!=null && !assigned
        if(op=="HasBeenSet")return node!=null && assigned
        if(node==null || !assigned)return false
        val empty=when(node.kind){DictionaryKind.NULL->true;DictionaryKind.STRING->node.scalar.isEmpty();DictionaryKind.DICTIONARY->node.entries.isEmpty();DictionaryKind.LIST->node.items.isEmpty();else->false}
        if(op=="IsEmpty")return empty
        if(op=="IsNotEmpty")return !empty
        if(op=="SameInstance")return node.kind==DictionaryKind.OBJECT && node.instance===expectedValue
        if(op=="EqualTo" || op=="NotEqualTo") {
            val equal=if(node.kind==DictionaryKind.OBJECT)node.instance===expectedValue else runCatching{same(node,encode(expected))}.getOrDefault(false)
            return if(op=="EqualTo")equal else !equal
        }
        if(op=="Contains" || op=="DoesNotContain") {
            val contains=when(node.kind) {
                DictionaryKind.DICTIONARY->{require(expectedValue is String){"字典包含比较需要键名"};node.entries.containsKey(expectedValue)}
                DictionaryKind.STRING->{require(expectedValue is String);node.scalar.contains(expectedValue)}
                DictionaryKind.LIST->{val wanted=encode(expected);val targets=if(wanted.kind==DictionaryKind.LIST)wanted.items else listOf(wanted);if(op=="Contains")targets.all{v->node.items.any{same(it,v)}}else return targets.none{v->node.items.any{same(it,v)}}}
                else->error("当前类型不支持包含比较")
            }
            return if(op=="Contains")contains else !contains
        }
        require(node.kind==DictionaryKind.INT64){"大小比较需要 Int"}
        val a=node.scalar.toLong();val b=if(expected is DictionaryValue){require(expected.kind==DictionaryKind.INT64);expected.scalar.toLong()}else VariableValues.long(requireNotNull(expected))
        return when(op){"GreaterThan"->a>b;"GreaterThanOrEQ"->a>=b;"LessThan"->a<b;"LessThanOrEQ"->a<=b;else->false}
    }
    /** Plain JSON is data; object declarations are edited as typed entries, never magic JSON keys. */
    fun fromJson(text:String):DictionaryValue {
        require(text.toByteArray().size<=MAX_BYTES){"字典 JSON 过大"}
        checkJsonDepth(text,MAX_DEPTH)
        return encode(CapabilityRules.plain(Wire.json.parseToJsonElement(text)))
    }
    fun checkJsonDepth(text:String,limit:Int=96) {
        var depth=0;var quoted=false;var escaped=false
        for(c in text) {
            if(quoted){if(escaped)escaped=false else if(c=='\\')escaped=true else if(c=='"')quoted=false}
            else when(c){'"'->quoted=true;'[','{'->{depth++;require(depth<=limit){"字典超过深度限制"}};']','}'->depth--}
        }
    }
    fun json(node:DictionaryValue):JsonElement=when(node.kind) {
        DictionaryKind.NULL->JsonNull
        DictionaryKind.STRING->JsonPrimitive(node.scalar)
        DictionaryKind.INT64->JsonPrimitive(node.scalar.toLong())
        DictionaryKind.BOOLEAN->JsonPrimitive(node.scalar.toBooleanStrict())
        DictionaryKind.LIST->JsonArray(node.items.map(::json))
        DictionaryKind.DICTIONARY->JsonObject(node.entries.mapValues{json(it.value)})
        DictionaryKind.OBJECT->error("对象条目请用条目编辑器操作，不能转换为普通 JSON")
    }
    fun hasObjectDeclarations(node:DictionaryValue):Boolean=node.kind==DictionaryKind.OBJECT || node.entries.values.any(::hasObjectDeclarations) || node.items.any(::hasObjectDeclarations)
}
