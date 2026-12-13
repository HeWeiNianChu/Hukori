package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.IdentityHashMap
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** null load means an unmigrated command. Empty means deliberately empty, not missing. */
interface VariablePersistence {
    fun load(owner:String):Map<String,VariableValue>?
    fun save(changes:List<VariableChange>)
}
data class VariableChange(val owner:String,val name:String,val value:VariableValue?)

/** One authority per Android user. Live objects never cross the persistence boundary. */
class VariableRegistry(private val persistence:VariablePersistence?=null,private val changed:()->Unit={}) : AutoCloseable {
    class Space internal constructor(val owner:String) {
        internal val values=ConcurrentHashMap<String,Cell>()
        internal val index=ConcurrentSkipListSet<String>()
        internal val gate=ReentrantReadWriteLock()
        @Volatile internal var retired=false
    }
    data class Cell(val definition:VariableValue,val value:Any?,val revision:Long) {
        @Volatile private var jsValue:Any?=null
        /** Decode once per revision; repeated JS Int List reads never copy the whole list. */
        fun javascriptValue():Any? {
            if(definition.type==VariableType.DICTIONARY)return definition.dictionary?.let{DictionaryValues.decode(it,true)}
            if(value==null || definition.type!=VariableType.INT64)return value
            jsValue?.let{return it}
            val converted=if(value is Long)java.math.BigInteger.valueOf(value)
                else java.util.Collections.unmodifiableList((value as List<*>).map{java.math.BigInteger.valueOf(it as Long)})
            jsValue=converted;return converted
        }
    }
    private data class Key(val owner:String,val name:String)
    private data class Pending(val change:VariableChange,val revision:Long)
    private class Retained(val value:Any,var references:Int,var cleanup:((Any)->Unit)?) {
        var retiring=false
    }
    private val events=KeyedVariableEvents()
    val occurrences=VariableOccurrences()
    private class CellListener(val names: Set<String>, val callback: (Map<String, Cell?>, Long, Throwable?) -> Unit)
    private val cellListeners = ConcurrentHashMap<String, CopyOnWriteArraySet<CellListener>>()
    /** Business snapshots never conflate transitions. Registration/seed excludes mutations in this
     * space; callbacks may only enqueue immutable data and never evaluate user predicates here. */
    fun observeCells(space: Space, names: Set<String>, callback: (Map<String, Cell?>, Long, Throwable?) -> Unit): AutoCloseable = lifecycle.read {
        require(names.isNotEmpty() && names.size <= 512)
        val listener = CellListener(names.toSet(), callback)
        space.gate.write {
            checkSpace(space)
            val entries = cellListeners.computeIfAbsent(space.owner) { CopyOnWriteArraySet() }
            require(entries.size < 2048) { "变量状态订阅超过预算" }
            entries += listener
            try { callback(names.associateWith { space.values[it] }, sequence.get(), null) }
            catch (t: Throwable) { entries -= listener; if (entries.isEmpty()) cellListeners.remove(space.owner, entries); throw t }
        }
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        AutoCloseable { if (closed.compareAndSet(false, true)) space.gate.write {
            cellListeners.computeIfPresent(space.owner) { _, entries ->
                entries.remove(listener); entries.takeIf { it.isNotEmpty() }
            }
        } }
    }
    /** Pins only owned object references; immutable scalar/dictionary structure needs no copy.
     * Called synchronously by a business observer before the mutation can retire its values. */
    fun retainObservedCell(cell: Cell?): AutoCloseable {
        val retained = IdentityHashMap<Any, Int>()
        cell?.let { DictionaryValues.visitObjects(objectTree(it)) { value -> retained[value] = (retained[value] ?: 0) + 1 } }
        synchronized(objects) {
            retained.forEach { (value, _) -> check(objects[value]?.retiring == false) { "对象状态已退出" } }
            retained.forEach { (value, count) -> objects.getValue(value).references += count }
        }
        val ended = java.util.concurrent.atomic.AtomicBoolean()
        return AutoCloseable {
            if (ended.compareAndSet(false, true)) {
                val cleanup = ArrayList<Retained>()
                synchronized(objects) {
                    retained.forEach { (value, count) -> objects[value]?.let { item ->
                        item.references -= count
                        check(item.references >= 0)
                        if (item.references == 0) {
                            if (item.cleanup == null) objects.remove(value)
                            else { item.retiring = true; pendingCleanup++; cleanup += item }
                        }
                    } }
                    retained.clear()
                }
                cleanup.forEach { release(it, "hukori-wait-observation") }
            }
        }
    }
    private fun publishCells(owner: String, values: Map<String, Cell?>, revision: Long) {
        cellListeners[owner]?.forEach { listener ->
            val changes = values.filterKeys { it in listener.names }
            if (changes.isNotEmpty()) runCatching { listener.callback(changes, revision, null) }
        }
    }
    private fun retireCellListeners() {
        val error = java.util.concurrent.CancellationException("变量状态源已退出或重置")
        cellListeners.values.forEach { entries -> entries.forEach { listener -> runCatching { listener.callback(emptyMap(), sequence.get(), error) } } }
        cellListeners.clear()
    }
    val stateSubscriptionCount get() = cellListeners.values.sumOf { it.size }
    /** Keyed invalidations are delivered outside mutation locks and carry a monotonic revision. */
    fun subscribe(owner:String,names:Set<String>,callback:(Long)->Unit):AutoCloseable=events.subscribe(owner,names,callback)
    private val deferredNotifications=ThreadLocal<MutableList<()->Unit>>()
    private fun afterMutation(block:()->Unit) { deferredNotifications.get()?.add(block) ?: block() }
    private val mutationDeadline=ThreadLocal<Long>()
    private fun checkDeadline(){val deadline=mutationDeadline.get();check(deadline==null || deadline==0L || System.nanoTime()<deadline){"变量请求已超时"}}
    fun <T> withDeadline(deadline:Long,block:()->T):T {
        val before=mutationDeadline.get();mutationDeadline.set(deadline)
        try{return block()}finally{if(before==null)mutationDeadline.remove()else mutationDeadline.set(before)}
    }
    private val lifecycle=ReentrantReadWriteLock()
    private val spaces=ConcurrentHashMap<String,Space>()
    private val retiredOwners=ConcurrentHashMap.newKeySet<String>()
    private val sequence=AtomicLong()
    private val dirty=ConcurrentHashMap<Key,Pending>()
    private val objects=IdentityHashMap<Any,Retained>()
    private val writerLock=ReentrantLock()
    private val writer=if(persistence==null)null else ScheduledThreadPoolExecutor(1,ThreadFactory { Thread(it,"hukori-variable-save").apply{isDaemon=true} }).apply { removeOnCancelPolicy=true }
    // Creation happens under lifecycle.read during a real owned-object release.
    // close holds lifecycle.write and cannot race an unobserved initialization.
    private val cleaning=lazy { ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,ArrayBlockingQueue(512),ThreadFactory { Thread(it,"hukori-object-cleanup").apply{isDaemon=true} }) }
    private val cleaners by cleaning
    private val scheduled=java.util.concurrent.atomic.AtomicBoolean()
    private val saveEvents=AtomicLong()
    private val cleanupErrors=ConcurrentHashMap<String,String>()
    @Volatile private var closing=false
    @Volatile var saveError:String="";private set
    private var pendingCleanup=0
    private var cleanupWorkers=0
    private val cleanupQueue=java.util.ArrayDeque<Pair<Retained,String>>()
    @Volatile var global:Space=getOrOpen("",emptyMap());private set

    private fun getOrOpen(owner:String,seeds:Map<String,VariableValue>):Space = lifecycle.read {
        check(!closing) { "变量运行时已关闭" }
        check(owner !in retiredOwners) { "指令参数作用域已删除" }
        return spaces.computeIfAbsent(owner) {
            val loaded=persistence?.load(owner)
            Space(owner).also { space ->
                (loaded ?: seeds).forEach { (name,definition) ->
                    VariableValues.name(name);VariableValues.validate(definition)
                    val value=VariableValues.durable(definition)
                    val cell=Cell(value,VariableValues.decode(value),sequence.incrementAndGet())
                    space.values[name]=cell;space.index.add(name)
                    if(loaded==null)mark(owner,name,value,cell.revision)
                }
                if(loaded==null && owner.isNotEmpty())mark(owner,"",null,sequence.incrementAndGet())
            }
        }
    }
    fun command(rule:RuleDefinition):Space=getOrOpen(rule.id,rule.parameters.mapValues{VariableValue(it.value)}+rule.commandParameters)
    fun space(owner:String):Space=spaces[owner]?.also(::checkSpace) ?: error("指令参数作用域尚未打开")
    fun registerNew(rule:RuleDefinition):Space = lifecycle.read { retiredOwners.remove(rule.id);command(rule) }
    private fun checkSpace(space:Space) { check(!closing && !space.retired && spaces[space.owner]===space) { "指令参数作用域已失效" } }
    fun cell(space:Space,name:String):Cell? { checkSpace(space);return space.values[name] }
    fun snapshot(space:Space):Map<String,Cell> {checkSpace(space);return space.values.toMap()}
    fun findCommand(owner:String):Space?=spaces[owner]?.takeUnless{it.retired}
    fun openedCommands()=spaces.keys.filter{it.isNotEmpty()}
    fun names(space:Space):List<String> { checkSpace(space);return space.index.toList() }
    fun page(space:Space,after:String,limit:Int):Pair<Map<String,Cell>,String> = space.gate.read {
        checkSpace(space);require(limit in 1..200)
        val values=linkedMapOf<String,Cell>()
        for(name in space.index.tailSet(after,false)) {
            val cell=space.values[name] ?: continue
            if(values.size==limit)return@read values to values.keys.last()
            values[name]=cell
        }
        values to ""
    }
    fun values(space:Space):Map<String,VariableValue> { checkSpace(space);return space.values.mapValues { it.value.definition } }
    fun info(space:Space,name:String,c:Cell?=cell(space,name)):VariableInfo? {
        c ?: return null
        val refs=if(c.definition.type==VariableType.OBJECT && c.value!=null)synchronized(objects){objects[c.value]?.references ?: 0}else 0
        return VariableInfo(name,VariableKind.of(c.definition).label,c.definition.isSet,c.revision,
            !dirty.containsKey(Key(space.owner,name)),c.value?.takeIf{c.definition.type==VariableType.OBJECT}?.javaClass?.name.orEmpty(),refs,
            if(cleanupErrors.containsKey("${space.owner}\u0000$name"))"FAILED" else "",saveError.ifEmpty{cleanupErrors["${space.owner}\u0000$name"].orEmpty()},
            c.definition.dictionary?.entries?.size ?: 0,DictionaryValues.objects(c.definition.dictionary))
    }
    fun create(space:Space,name:String,kind:VariableKind,value:Any?=null,borrowed:Boolean=false,cleanup:((Any)->Unit)?=null):Cell =
        mutate(space,name) { old -> check(old==null){"变量名称已存在：$name"};make(kind,value,borrowed,cleanup) }!!
    fun set(space:Space,name:String,value:Any?,borrowed:Boolean=false,cleanup:((Any)->Unit)?=null,expectedKind:VariableKind?=null):Cell =
        mutate(space,name) { old ->
            val kind=VariableKind.of(requireNotNull(old){"变量不存在：$name"}.definition)
            require(expectedKind==null || kind==expectedKind){"变量类型已改变，请刷新"}
            make(kind,value,borrowed,cleanup)
        }!!
    fun define(space:Space,name:String,value:VariableValue,expected:Long?=null,createOnly:Boolean=false):Cell {
        VariableValues.validate(value)
        require(value.type!=VariableType.OBJECT || !value.isSet){"Object 实例必须通过脚本写入"}
        value.dictionary?.let(DictionaryValues::requireData)
        return mutate(space,name,expected) { old -> check(!createOnly || old==null){"变量名称已存在：$name"};val safe=value.copy(dictionary=value.dictionary?.let(DictionaryValues::freeze));Candidate(safe,VariableValues.decode(safe)) }!!
    }
    fun modify(space:Space,name:String,op:String,operand:Any?):Cell = mutate(space,name) { old ->
        val before=requireNotNull(old){"变量不存在：$name"}
        val after=VariableOperations.modify(before.definition,op,operand)
        after.dictionary?.let(DictionaryValues::requireRuntime)
        Candidate(after,VariableValues.decode(after))
    }!!
    /** Compatibility transforms remain atomic, even for read/modify/write increments. */
    fun transform(space:Space,name:String,change:(VariableValue?)->VariableValue):Cell = mutate(space,name) { old ->
        require(old?.definition?.type !in setOf(VariableType.OBJECT,VariableType.DICTIONARY)){"旧文本操作不能修改对象或字典"}
        val value=change(old?.definition);Candidate(value,VariableValues.decode(value))
    }!!
    fun clear(space:Space,name:String):Cell=mutate(space,name) { old ->
        Candidate(VariableKind.of(requireNotNull(old){"变量不存在：$name"}.definition).empty(),null)
    }!!
    fun delete(space:Space,name:String,expected:Long?=null):Boolean {
        var removed=false
        mutate(space,name,expected){removed=it!=null;null}
        return removed
    }
    fun compare(space:Space,name:String,op:String,expected:Any?,legacy:Boolean=false):Boolean {
        val value=cell(space,name)
        return VariableOperations.compare(value?.definition,value?.value,op,expected,legacy)
    }
    fun rename(space:Space,name:String,next:String,expected:Long?=null):Unit = lifecycle.read {
        if(name==next)return
        VariableValues.name(next)
        val moved=occurrences.commit(space.owner) {
            var before:Cell?=null
            val moved=space.gate.write {
                checkSpace(space);checkDeadline();val old=space.values[name] ?: error("变量不存在：$name")
                check(expected==null||expected==old.revision){"变量已被修改，请刷新"}
                check(!space.values.containsKey(next)){"变量名称已存在：$next"}
                before=old
                val version=sequence.incrementAndGet();val result=old.copy(revision=version)
                space.values[next]=result;space.values.remove(name);space.index.add(next);space.index.remove(name)
                mark(space.owner,name,null,version,notify=false);mark(space.owner,next,VariableValues.durable(old.definition),version,notify=false)
                if (cellListeners.containsKey(space.owner)) publishCells(space.owner, mapOf(name to null, next to result), version)
                result
            }
            occurrences.publish(space.owner,next,before,moved,moved.revision,name)
            moved
        }
        afterMutation { events.signal(space.owner,name,moved.revision);events.signal(space.owner,next,moved.revision);changed() }
    }
    fun edit(space:Space,name:String,next:String,value:VariableValue,expected:Long?=null):Unit = lifecycle.read {
        VariableValues.name(next);VariableValues.validate(value)
        val notifications=ArrayList<()->Unit>()
        check(deferredNotifications.get()==null) { "不能嵌套编辑变量" }
        deferredNotifications.set(notifications)
        try {
            occurrences.commit(space.owner) {
                space.gate.write {
                    checkSpace(space);checkDeadline()
                    val old=space.values[name] ?: error("变量不存在：$name")
                    check(expected==null || expected==old.revision){"变量已被修改，请刷新"}
                    check(next==name || !space.values.containsKey(next)){"变量名称已存在：$next"}
                    occurrences.batch(space.owner) {
                        // Preserve a live Object. All potentially failing input checks precede the move.
                        if(old.definition.type!=VariableType.OBJECT || value.type!=VariableType.OBJECT)define(space,name,value,expected)
                        if(next!=name) {
                            val current=requireNotNull(space.values[name])
                            val revision=sequence.incrementAndGet()
                            space.values[next]=current.copy(revision=revision);space.values.remove(name)
                            space.index.add(next);space.index.remove(name)
                            mark(space.owner,name,null,revision,notify=false)
                            mark(space.owner,next,VariableValues.durable(current.definition),revision,notify=false)
                            afterMutation { events.signal(space.owner,name,revision);events.signal(space.owner,next,revision);changed() }
                        }
                    }
                    val finalCell=requireNotNull(space.values[next])
                    if (cellListeners.containsKey(space.owner) && (next!=name || old.revision!=finalCell.revision)) {
                        publishCells(space.owner, if(next==name) mapOf(name to finalCell) else mapOf(name to null, next to finalCell), finalCell.revision)
                    }
                    occurrences.publish(space.owner,next,old,finalCell,finalCell.revision,name)
                }
            }
        } finally {
            deferredNotifications.remove()
            notifications.forEach { it() }
        }
    }
    private data class Candidate(val definition:VariableValue,val value:Any?,val borrowed:Boolean=false,val cleanup:((Any)->Unit)?=null,
        val entryChange:Boolean=false,val removed:DictionaryValue?=null,val added:DictionaryValue?=null)
    private fun make(kind:VariableKind,value:Any?,borrowed:Boolean,cleanup:((Any)->Unit)?):Candidate =
        if(kind==VariableKind.OBJECT)Candidate(kind.empty().copy(isSet=value!=null),value,borrowed,cleanup)
        else VariableValues.encode(kind,value).let{it.dictionary?.let(DictionaryValues::requireRuntime);Candidate(it,VariableValues.decode(it))}
    private fun mutate(space:Space,name:String,expected:Long?=null,change:(Cell?)->Candidate?):Cell? = lifecycle.read {
        VariableValues.name(name)
        val toClean=ArrayList<Retained>(1)
        var committedRevision=0L
        var before:Cell?=null
        val next=occurrences.commit(space.owner) {
        val result=space.gate.read {
            checkSpace(space)
            space.values.compute(name) { _,old ->
                before=old
                checkDeadline()
                check(expected==null || old?.revision==expected){"变量已被修改，请刷新"}
                val c=change(old)?.let{if(old?.definition?.secret==true)it.copy(definition=it.definition.copy(secret=true))else it}
                val oldTree=if(c?.entryChange==true)c.removed else old?.let(::objectTree)
                val newTree=if(c?.entryChange==true)c.added else c?.let{objectTree(it.definition,it.value)}
                if(DictionaryValues.objects(oldTree)>0 || DictionaryValues.objects(newTree)>0) synchronized(objects) {
                    val outgoing=IdentityHashMap<Any,Int>();val incoming=IdentityHashMap<Any,Int>()
                    DictionaryValues.visitObjects(oldTree){outgoing[it]=(outgoing[it] ?: 0)+1}
                    DictionaryValues.visitObjects(newTree){incoming[it]=(incoming[it] ?: 0)+1}
                    incoming.keys.forEach{check(objects[it]?.retiring!=true){"对象正在清理，不能重新保存"}}
                    incoming.forEach{(instance,count)->
                        val close=if(c?.borrowed==true)null else c?.cleanup ?: if(instance is AutoCloseable)({o:Any->(o as AutoCloseable).close()})else null
                        val retained=objects[instance]
                        if(retained==null)objects[instance]=Retained(instance,count,close)
                        else {retained.references+=count;if(c?.borrowed!=true && (c?.cleanup!=null || retained.cleanup==null))retained.cleanup=close}
                    }
                    outgoing.forEach{(instance,count)->objects[instance]?.let{retained->
                        retained.references-=count
                        if(retained.references==0) {
                            if(retained.cleanup==null)objects.remove(instance)
                            else {retained.retiring=true;pendingCleanup++;toClean+=retained}
                        }
                    }}
                }
                if(c==null && old==null)return@compute null
                if(c==null)space.index.remove(name)else if(old==null)space.index.add(name)
                val revision=sequence.incrementAndGet()
                // Keep persistence revisions ordered under compute, even if a later
                // writer flushes before this thread gets to deliver its invalidation.
                mark(space.owner,name,c?.definition?.let(VariableValues::durable),revision,notify=false)
                committedRevision=revision
                c?.let{Cell(it.definition,it.value,revision)}.also { cell ->
                    if (deferredNotifications.get()==null && cellListeners.containsKey(space.owner)) publishCells(space.owner, mapOf(name to cell), revision)
                }
            }
        }
        if(committedRevision!=0L)occurrences.publish(space.owner,name,before,result,committedRevision)
        result
        }
        // Readers do not acquire the map's compute lock. Invalidate only after the new
        // Cell (or deletion) is visible; an early callback could otherwise read the old
        // value and consume the only event for this revision.
        afterMutation {
            if(committedRevision!=0L)events.signal(space.owner,name,committedRevision)
            toClean.forEach{release(it,"${space.owner}\u0000$name")}
            changed()
        };return next
    }
    private fun objectTree(cell:Cell)=objectTree(cell.definition,cell.value)
    private fun objectTree(definition:VariableValue,value:Any?):DictionaryValue?=when(definition.type) {
        VariableType.OBJECT->if(value!=null)DictionaryValues.objectValue(value)else null
        VariableType.DICTIONARY->definition.dictionary
        else->null
    }
    fun dictionary(space:Space,name:String):Cell {
        val cell=cell(space,name) ?: error("变量不存在：$name")
        require(cell.definition.type==VariableType.DICTIONARY){"需要 Dictionary"};return cell
    }
    fun clearDictionary(space:Space,name:String):Cell=mutate(space,name){old->
        require(old?.definition?.type==VariableType.DICTIONARY){"需要已存在的 Dictionary"}
        Candidate(VariableKind.DICTIONARY.empty(),null)
    }!!
    fun deleteDictionary(space:Space,name:String):Boolean {
        mutate(space,name){old->require(old?.definition?.type==VariableType.DICTIONARY){"需要已存在的 Dictionary"};null};return true
    }
    fun dictionaryEntry(space:Space,name:String,key:String):DictionaryValue? {
        VariableValues.name(key);return dictionary(space,name).definition.dictionary?.entries?.get(key)
    }
    fun setDictionaryEntry(space:Space,name:String,key:String,value:DictionaryValue,expected:Long?=null,
        borrowed:Boolean=false,cleanup:((Any)->Unit)?=null,createOnly:Boolean=false):Cell {
        VariableValues.name(key);val safe=DictionaryValues.freeze(value);DictionaryValues.requireRuntime(safe)
        return mutate(space,name,expected){old->
            require(old?.definition?.type==VariableType.DICTIONARY){"需要已存在的 Dictionary"}
            val root=old.definition.dictionary ?: DictionaryValues.empty()
            check(!createOnly || key !in root.entries){"字典键已存在：$key"}
            val after=DictionaryValues.put(root,key,safe)
            Candidate(old.definition.copy(isSet=true,dictionary=after),DictionaryValues.decode(after),borrowed,cleanup,true,root.entries[key],safe)
        }!!
    }
    fun removeDictionaryEntry(space:Space,name:String,key:String,expected:Long?=null):Boolean {
        VariableValues.name(key);var found=false
        mutate(space,name,expected){old->
            require(old?.definition?.type==VariableType.DICTIONARY){"需要已存在的 Dictionary"}
            val root=old.definition.dictionary
            val before=root?.entries?.get(key);found=before!=null
            val after=if(root!=null && found)DictionaryValues.remove(root,key)else root
            Candidate(old.definition.copy(dictionary=after),after?.let{DictionaryValues.decode(it)},entryChange=true,removed=before)
        };return found
    }
    fun compareDictionaryEntry(space:Space,name:String,key:String,op:String,expected:Any?)=
        DictionaryValues.compare(dictionaryEntry(space,name,key),op,expected)
    private fun release(retained:Retained,key:String) {
        synchronized(objects) {
            cleanupQueue.addLast(retained to key)
            if(cleanupWorkers>=2)return
            cleanupWorkers++
        }
        cleaners.execute {
            while(true) {
                val item=synchronized(objects) {
                    cleanupQueue.pollFirst() ?: run {cleanupWorkers--;return@execute}
                }
                val (value,location)=item
                try {value.cleanup?.invoke(value.value);cleanupErrors.remove(location)}
                catch(error:Throwable) {
                    if(error is VirtualMachineError || error is ThreadDeath)throw error
                    if(cleanupErrors.size>=128)cleanupErrors.keys.firstOrNull()?.let(cleanupErrors::remove)
                    cleanupErrors[location]=(error.message ?: error.javaClass.name).take(256)
                } finally {
                    synchronized(objects){objects.remove(value.value);pendingCleanup--;objects.notifyAllCompat()}
                    changed()
                }
            }
        }
    }
    fun status(space:Space):VariableStatus {
        checkSpace(space)
        val prefix="${space.owner}\u0000"
        return synchronized(objects) { VariableStatus(dirty.keys.count{it.owner==space.owner},objects.size,pendingCleanup,saveError,
            cleanupErrors.filterKeys{it.startsWith(prefix)}.mapKeys{it.key.removePrefix(prefix)}) }
    }
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") private fun Any.notifyAllCompat()=(this as java.lang.Object).notifyAll()
    fun hasObjects():Boolean=synchronized(objects){objects.isNotEmpty()||pendingCleanup>0}
    fun objectCount():Int=synchronized(objects){objects.size}
    fun awaitCleanup(timeoutMs:Long=5000):Boolean {
        val end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(objects) {
            while(pendingCleanup>0) {
                val left=end-System.nanoTime();if(left<=0)return false
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                (objects as java.lang.Object).wait(maxOf(1,TimeUnit.NANOSECONDS.toMillis(left)))
            }
        };return true
    }
    /** Revocation is separate from disabling/repreparing a rule. Only actual deletion calls this. */
    fun retireCommand(owner:String):Unit = lifecycle.read {
        require(owner.isNotEmpty())
        val space=spaces[owner]
        if(space!=null)space.gate.write {
            // Delete through the same ownership accounting. The write lock is reentrant.
            names(space).forEach { delete(space,it) }
            space.retired=true;spaces.remove(owner,space)
        }
        retiredOwners+=owner
        mark(owner,"",null,sequence.incrementAndGet())
    }
    private fun mark(owner:String,name:String,value:VariableValue?,revision:Long,notify:Boolean=true) {
        if(notify && name.isNotEmpty())events.signal(owner,name,revision)
        if(persistence==null)return
        val key=Key(owner,name);val update=Pending(VariableChange(owner,name,value),revision)
        dirty.compute(key){_,old->if(old==null || old.revision<revision)update else old}
        saveEvents.incrementAndGet()
        schedule(100)
    }
    private fun schedule(delay:Long) {
        if(!closing && scheduled.compareAndSet(false,true))checkNotNull(writer).schedule({
            val event=saveEvents.get()
            try { flush() }catch(error:Exception){saveError=(error.message ?: error.javaClass.simpleName).take(256)}
            finally {
                scheduled.set(false)
                // Only a real mutation during this write requests another batch. Failed writes
                // remain dirty until a new edit or explicit flush; no periodic retry wakeups.
                if(dirty.isNotEmpty() && !closing && saveEvents.get()!=event)schedule(100)
            }
        },delay,TimeUnit.MILLISECONDS)
    }
    /** Serializes external durable edits with queued writes, preventing an older batch from winning. */
    fun <T> persistenceBarrier(block:()->T):T=lifecycle.write { writerLock.withLock { flush();block().also{flush()} } }
    fun flush() {
        writerLock.withLock {
            // Snapshot after acquiring the writer: includes any replacement of an earlier pending value.
            val batch=dirty.entries.associate{it.key to it.value}
            if(batch.isNotEmpty()) {
                try { persistence?.save(batch.values.map{it.change});saveError="" }
                catch(error:Exception){saveError=(error.message ?: error.javaClass.simpleName).take(256);changed();throw error}
                batch.forEach{(key,value)->dirty.remove(key,value)}
            }
        };changed()
    }
    /** Stop mutations before flushing and acquiring the store's exclusive reset lock. Old scopes are revoked. */
    fun <T> reset(block:()->T):T=lifecycle.write { writerLock.withLock {
        check(!hasObjects()){ "仍有对象实例或清理任务，请先主动释放" }
        flush()
        try { block() } finally {
            retireCellListeners()
            spaces.values.forEach{it.retired=true};spaces.clear();retiredOwners.clear();cleanupErrors.clear()
            global=getOrOpen("",emptyMap());occurrences.invalidate();events.invalidate(sequence.incrementAndGet())
        }
    } }
    fun awaitClosed(timeoutMs:Long):Boolean {
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun remaining()=TimeUnit.NANOSECONDS.toMillis((deadline-System.nanoTime()).coerceAtLeast(0))
        return occurrences.awaitClosed(remaining()) && events.awaitClosed(remaining()) &&
            (writer?.awaitTermination(remaining(),TimeUnit.MILLISECONDS) != false) &&
            (!cleaning.isInitialized() || cleaners.awaitTermination(remaining(),TimeUnit.MILLISECONDS))
    }
    override fun close():Unit = lifecycle.write {
        check(!hasObjects()){ "仍有活对象；请先显式释放，不能卸载运行时" }
        flush();closing=true;retireCellListeners();events.close();occurrences.close();writer?.shutdown();if(cleaning.isInitialized())cleaners.shutdown()
    }
}
