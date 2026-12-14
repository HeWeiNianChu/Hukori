package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*

interface NotificationPort {
    fun observe(user:Int,removed:(NotificationPublisher,String,String)->Unit,disconnected:()->Unit):AutoCloseable = AutoCloseable {}
    fun exchange(user:Int,publisher:NotificationPublisher,request:NotificationHostRequest,token:RunToken?=null):NotificationHostReply
}
interface NotificationPersistence {
    fun load(user:Int):List<NotificationPublication>
    fun save(value:NotificationPublication)
    fun remove(value:NotificationPublication)
}
/** Owns only durable, bounded data. Platform work is serialized on a bounded notification lane. */
class NotificationRuntime(private val host:RuntimeHost,private val port:NotificationPort,private val persistence:NotificationPersistence,
    private val launch:(NotificationPublication,List<DialogActionStep>,String,AutoCloseable)->String,
    private val report:(Throwable)->Unit={}) : AutoCloseable {
    private val worker=object:ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,ArrayBlockingQueue<Runnable>(128),
        {r->Thread(r,"HukoriNotifications").apply { isDaemon=true }},ThreadPoolExecutor.AbortPolicy()) {
        override fun terminated() {
            entries.values.forEach { runCatching { it.release() }.onFailure(report) }
            entries.clear();uncertain.clear();runCatching { stopObserving() }.onFailure(report)
        }
    }
    private val deadlines=ScheduledThreadPoolExecutor(1,{r->Thread(r,"HukoriNotificationDeadline").apply { isDaemon=true }}).apply {
        removeOnCancelPolicy=true;setKeepAliveTime(10,TimeUnit.SECONDS);allowCoreThreadTimeOut(true)
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }
    private class Entry(var value:NotificationPublication,var subscription:AutoCloseable?=null) {
        var deadline:ScheduledFuture<*>?=null
        fun release() {
            try { subscription?.close() } finally { subscription=null;deadline?.cancel(false);deadline=null }
        }
        val refreshing=AtomicBoolean();val dirty=AtomicBoolean();val invoking=AtomicBoolean()
    }
    private val entries=ConcurrentHashMap<String,Entry>()
    // A transport failure can follow a successful submission. Keep at most one uncertain
    // generation per key; never resend it or let a variable event overwrite it.
    private val uncertain=ConcurrentHashMap<String,NotificationPublication>()
    private var observation:AutoCloseable?=null
    private var observationUser=-1
    private val closed=AtomicBoolean()
    private fun stopObserving() { observation?.close();observation=null;observationUser=-1 }
    private fun observe(user:Int) {
        if(observation!=null && observationUser==user)return
        stopObserving()
        observation=port.observe(user,{ publisher,key,token->
            runCatching { enqueue(Runnable {
                val value=listOfNotNull(uncertain[key],entries[key]?.value).firstOrNull { it.token==token } ?: return@Runnable
                if(value.handle.user!=user || value.handle.publisher!=publisher || value.token!=token)return@Runnable
                // Also removes a same-generation update racing a system dismissal. Never repost.
                runCatching { port.exchange(user,publisher,NotificationHostRequest("REMOVE",key=key,token=token)) }.onFailure(report)
                runCatching { retire(key) }.onFailure(report)
            }) }.onFailure(report)
        },{
            runCatching { enqueue(Runnable {
                runCatching { stopObserving() }.onFailure(report)
                entries.values.forEach { it.release() };entries.clear();uncertain.clear()
            }) }.onFailure(report)
        })
        observationUser=user
    }
    private fun ownedCount()=(entries.keys+uncertain.keys).size
    val idle get()=worker.activeCount==0 && worker.queue.isEmpty() && entries.values.none { it.invoking.get() }
    fun register(handlers:CapabilityHandlers) {
        NotificationSpecs.publishers.forEach { provider->handlers.registerPrepared(provider,{node->
            val spec=NotificationSpecs.parse(node);NotificationSpecs.validate(spec)
            PreparedScript { bindings,token->
                token.check();host.checkScope(token.executionScope)
                val value=capture(node,spec,bindings,token)
                val future=CompletableFuture<Any?>()
                val work=Runnable {
                    try { check(!closed.get());token.check();host.checkScope(token.executionScope);future.complete(publish(provider,value,token)) }
                    catch(t:Throwable) {
                        if(entries.isEmpty() && uncertain.isEmpty())runCatching { stopObserving() }.onFailure(report)
                        future.completeExceptionally(t)
                    }
                }
                enqueue(work)
                PendingAction(future) { worker.remove(work);future.completeExceptionally(CancellationException("通知操作已取消；已提交的通知不撤回")) }
            }
        },ConditionHandler { error("通知发布不是条件") }) }
    }
    private fun enqueue(work:Runnable) { check(!closed.get());worker.execute(work) }
    private fun safe(work:()->Unit) { try { work() } catch(t:Throwable) { runCatching { report(t) } } }
    private fun key(user:Int,owner:String,node:String,business:String)=MessageDigest.getInstance("SHA-256")
        .digest("$user\u0000$owner\u0000${business.ifEmpty { node }}".toByteArray()).joinToString("") { "%02x".format(it) }
    private fun capture(node:ScriptNode,spec:NotificationSpec,bindings:Map<String,Any?>,token:RunToken):NotificationPublication {
        val owner=VariableInvocation.current()?.owner ?: error("通知缺少指令归属")
        val source=RuntimeInputReferences(host,bindings,owner)
        val bodyRefs=NotificationSpecs.strings(spec).flatMap { InputReferences.dependencies(it,source) }.toSet()
        val actionText=mutableListOf<String>()
        fun strings(v:JsonElement) { when(v) { is JsonPrimitive->if(v.isString)actionText+=v.content;is JsonObject->v.values.forEach(::strings);is JsonArray->v.forEach(::strings);else->Unit } }
        NotificationSpecs.actions(spec).forEach { step->strings(Wire.json.encodeToJsonElement(step)) }
        val refs=bodyRefs+actionText.flatMap { InputReferences.dependencies(it,source) }
        val context=refs.filter { it.first==InputReferences.Kind.CONTEXT }.associate { (_,name)->name to DialogCapabilities.json(source.get(InputReferences.Kind.CONTEXT,name)?.value) }
        val local=bindings["__hukori_locals"] as? VariableRegistry
        val locals=refs.filter { it.first==InputReferences.Kind.LOCAL }.associate { (_,name)->
            val definition=requireNotNull(local?.cell(local.global,name)?.definition)
            require(definition.type!=VariableType.OBJECT && DictionaryValues.objects(definition.dictionary)==0) { "通知不能保留活对象" }
            name to VariableValues.durable(definition)
        }
        val args=refs.filter { it.first==InputReferences.Kind.PARAMETER }.associate { (_,name)->name to DialogCapabilities.json(source.get(InputReferences.Kind.PARAMETER,name)?.value) }
        val globals=if(spec.watchGlobals)bodyRefs.filter { it.first==InputReferences.Kind.GLOBAL }.map { it.second }.toSet() else emptySet()
        require(globals.size<=128)
        val rawExpanded=NotificationSpecs.mapText(spec) { InputReferences.render(InputReferences.resolve(it,source).value) }
        val resolvedTimer=if(rawExpanded.template==NotificationTemplate.TIMER)
            NotificationSpecs.resolveTimerEndMillis(rawExpanded.timerEndMillis,System.currentTimeMillis())
        else rawExpanded.timerEndMillis
        val expanded=if(resolvedTimer==rawExpanded.timerEndMillis)rawExpanded else rawExpanded.copy(timerEndMillis=resolvedTimer)
        val business=InputReferences.render(InputReferences.resolve(spec.businessKey,source).value)
        val handle=NotificationHandle(token.executionScope.toInt(),owner,node.id,key(token.executionScope.toInt(),owner,node.id,business),spec.publisher)
        // Callback arguments keep JSON scalar/container types; reply references are resolved on click.
        fun action(a:DialogActionStep)=a.copy(arguments=a.arguments.mapValues { (_,v)->if(v is JsonPrimitive && v.isString && !v.content.contains("{notificationReply}"))DialogCapabilities.json(InputReferences.resolve(v.content,source).value) else v })
        // Freeze literal relative countdown (+ms) to its resolved deadline so watchGlobals refreshes do not reset it.
        val frozenTimer=if(spec.template==NotificationTemplate.TIMER && NotificationSpecs.parseRelativeTimerMs(spec.timerEndMillis)!=null) resolvedTimer else spec.timerEndMillis
        val frozen=NotificationSpecs.forHost(spec).copy(timerEndMillis=frozenTimer,bodyActions=spec.bodyActions.map(::action),buttons=spec.buttons.map { it.copy(actions=it.actions.map(::action)) })
        return NotificationPublication(handle,expanded.copy(version=frozen.version,bodyActions=frozen.bodyActions,buttons=expanded.buttons.mapIndexed { i,b->b.copy(actions=frozen.buttons[i].actions) }),frozen,
            context=context,locals=locals,arguments=args,dependencies=globals,dependencyKinds=globals.associateWith { host.variables?.cell(host.variables!!.global,it)?.definition?.let(VariableKind::of)?.name.orEmpty() }).also {
            require(Wire.json.encodeToString(it).toByteArray().size<=NotificationSpecs.MAX_BYTES) { "通知和必要上下文超过大小限制" }
        }
    }
    private fun publish(provider:String,draft:NotificationPublication,token:RunToken):Any {
        val key=draft.handle.key
        observe(draft.handle.user)
        if(uncertain.containsKey(key))reconcile(draft.handle.publisher,draft.handle.user)
        check(!uncertain.containsKey(key)) { "上一次通知提交结果未知，请等待宿主恢复后再操作" }
        val old=entries[key]?.value
        require(old==null || old.handle.publisher==draft.handle.publisher) { "不能更改已存在通知的发布来源" }
        require(ownedCount()<128 || old!=null) { "活动通知达到上限" }
        val finish=provider==SystemControls.FINISH
        if(provider!=SystemControls.POST && old==null)throw CapabilityUnavailable("通知不存在或宿主尚未完成恢复")
        if(finish && draft.spec.finishRemove) {
            val reply=port.exchange(draft.handle.user,draft.handle.publisher,NotificationHostRequest("REMOVE",key=key,token=old!!.token),token)
            if(reply.status in setOf("SUBMITTED","ABSENT"))retire(key)
            return mapOf("status" to reply.status,"key" to key)
        }
        val finishedSpec=if(finish)draft.spec.copy(version=old!!.spec.version,channel=old.spec.channel,sound=old.spec.sound,vibration=old.spec.vibration,publisherName=old.spec.publisherName) else draft.spec
        val finishedSource=if(finish)draft.source.copy(version=old!!.source.version,channel=old.source.channel,sound=old.source.sound,vibration=old.source.vibration,publisherName=old.source.publisherName) else draft.source
        val current=if(finish)draft.copy(spec=finishedSpec.copy(live=false,ongoing=false,template=NotificationTemplate.TEXT,watchGlobals=false,
            bodyActions=old!!.spec.bodyActions,buttons=old.spec.buttons),source=finishedSource.copy(live=false,ongoing=false,template=NotificationTemplate.TEXT,
            watchGlobals=false,bodyActions=old.source.bodyActions,buttons=old.source.buttons),context=old.context,locals=old.locals,arguments=old.arguments,dependencies=emptySet()) else draft
        val next=current.copy(token=if(old!=null && NotificationSpecs.sameCallbacks(old,current))old.token else UUID.randomUUID().toString())
        NotificationSpecs.validate(next.spec,deferred=false)
        validateDeadline(next.spec)
        persistence.save(next) // Before submission; restore only matches an existing host token.
        val reply=try {
            port.exchange(next.handle.user,next.handle.publisher,NotificationHostRequest(if(provider==SystemControls.POST)"POST" else "UPDATE",next,token=old?.token.orEmpty()),token)
        } catch(t:Throwable) {
            uncertain[key]=next;entries[key]?.release();report(t)
            return mapOf("status" to "UNKNOWN","key" to key,"publisher" to next.handle.publisher.name,
                "detail" to "通知可能已提交；未自动重试，宿主恢复时核对现有通知")
        }
        if(reply.status=="UNKNOWN") {
            uncertain[key]=next;entries[key]?.release()
            return mapOf("status" to "UNKNOWN","key" to key,"detail" to reply.detail)
        }
        if(reply.status!="SUBMITTED") {
            if(old?.token!=next.token)persistence.remove(next) else if(old!=null)persistence.save(old)
            if(reply.status=="ABSENT")retire(key)
            if(entries.isEmpty() && uncertain.isEmpty())stopObserving()
            throw CapabilityUnavailable(reply.detail.ifBlank { reply.status })
        }
        val entry=Entry(next);entries.put(key,entry)?.release()
        if(old!=null && old.token!=next.token)runCatching { persistence.remove(old) }.onFailure(report)
        if(closed.get()) { entry.release();entries.remove(key,entry) }
        else runCatching { subscribe(entry) }.onFailure(report)
        return mapOf("status" to reply.status,"key" to key,"publisher" to next.handle.publisher.name,"promotionRequested" to reply.promoted,"detail" to reply.detail)
    }
    private fun subscribe(entry:Entry) {
        if(closed.get())return
        val value=entry.value
        armDeadline(entry)
        if(value.dependencies.isEmpty())return
        entry.subscription=host.variables?.subscribe("",value.dependencies) { refresh(entry) }
        refresh(entry) // closes the subscribe/baseline race with one bounded read.
    }
    private fun validateDeadline(spec:NotificationSpec) {
        if(spec.live && spec.template==NotificationTemplate.TIMER && spec.countdown) {
            val time=spec.timerEndMillis.toLongOrNull() ?: error("计时器需要 Unix 毫秒时间")
            require(time>0 && time-System.currentTimeMillis()<=31_536_000_000L) { "通知计时最长一年" }
        }
    }
    private fun armDeadline(entry:Entry) {
        entry.deadline?.cancel(false);entry.deadline=null
        val spec=entry.value.spec
        if(spec.live && spec.template==NotificationTemplate.TIMER && spec.countdown) {
            val time=spec.timerEndMillis.toLongOrNull() ?: return
            val delay=(time-System.currentTimeMillis()).coerceAtLeast(0)
            require(delay<=31_536_000_000L) { "通知计时最长一年" }
            entry.deadline=deadlines.schedule({
                runCatching { enqueue(Runnable {
                    if(entries[entry.value.handle.key]!==entry || entry.value.handle.user.toLong()!=host.executionScope())return@Runnable
                    val value=entry.value
                    try {
                        val next=value.copy(spec=value.spec.copy(live=false,ongoing=false,template=NotificationTemplate.TEXT,watchGlobals=false),source=value.source.copy(live=false,ongoing=false,template=NotificationTemplate.TEXT,watchGlobals=false),dependencies=emptySet())
                        val request=if(spec.finishRemove)NotificationHostRequest("REMOVE",key=value.handle.key,token=value.token) else NotificationHostRequest("UPDATE",next,token=value.token)
                        val response=update(entry,next,request)
                        if(response.status=="ABSENT" || response.status=="SUBMITTED" && spec.finishRemove)retire(value.handle.key)
                        else if(response.status=="SUBMITTED") { entry.release();entry.value=next;persistence.save(next) }
                        else error(response.detail.ifBlank { response.status })
                    } catch(t:Throwable) { report(t) }
                }) }.onFailure(report)
            },delay,TimeUnit.MILLISECONDS)
        }
    }
    private fun refresh(entry:Entry) {
        if(closed.get())return
        entry.dirty.set(true)
        if(!entry.refreshing.compareAndSet(false,true))return
        try { enqueue(Runnable {
            entry.dirty.set(false)
            try { render(entry) } catch(t:Throwable) { report(t) }
            finally { entry.refreshing.set(false);if(entry.dirty.get() && entries[entry.value.handle.key]===entry)refresh(entry) }
        }) } catch(t:Throwable) { entry.refreshing.set(false);report(t) }
    }
    private fun render(entry:Entry) {
        val value=entry.value
        if(closed.get() || uncertain.containsKey(value.handle.key) || entries[value.handle.key]!==entry || value.handle.user.toLong()!=host.executionScope())return
        val source=object:InputReferences.Source {
            override fun names(kind:InputReferences.Kind):Collection<String> = when(kind) {
                InputReferences.Kind.GLOBAL->value.dependencies;InputReferences.Kind.LOCAL->value.locals.keys
                InputReferences.Kind.PARAMETER->value.arguments.keys;InputReferences.Kind.CONTEXT->value.context.keys
            }
            override fun get(kind:InputReferences.Kind,name:String):InputReferences.Value? = when(kind) {
                InputReferences.Kind.GLOBAL->host.variables?.let { r->r.cell(r.global,name)?.takeIf { VariableKind.of(it.definition).name==value.dependencyKinds[name] && it.definition.isSet }?.let { InputReferences.Value(it.value) } } ?: InputReferences.Value("［变量不可用：$name］")
                InputReferences.Kind.LOCAL->value.locals[name]?.let { InputReferences.Value(it.value()) }
                InputReferences.Kind.PARAMETER->value.arguments[name]?.let { InputReferences.Value(CapabilityRules.plain(it)) }
                InputReferences.Kind.CONTEXT->value.context[name]?.let { InputReferences.Value(CapabilityRules.plain(it)) }
            }
        }
        var spec=NotificationSpecs.mapText(value.source) { InputReferences.render(InputReferences.resolve(it,source).value) }
        if(spec.template==NotificationTemplate.TIMER && NotificationSpecs.parseRelativeTimerMs(spec.timerEndMillis)!=null) {
            spec=spec.copy(timerEndMillis=NotificationSpecs.resolveTimerEndMillis(spec.timerEndMillis,System.currentTimeMillis()))
        }
        // Resolved references must be concrete numbers, including bounds and timer deadlines.
        // Keep the original source subscribed so the next valid event restores its native template.
        if(spec.template in setOf(NotificationTemplate.PROGRESS,NotificationTemplate.TIMER) &&
            runCatching { NotificationSpecs.validate(spec,deferred=false);validateDeadline(spec) }.isFailure)
            spec=spec.copy(template=NotificationTemplate.TEXT,text="通知数据暂不可用",live=false)
        if(spec==value.spec)return
        val next=value.copy(spec=spec)
        val reply=update(entry,next,NotificationHostRequest("UPDATE",next,token=value.token))
        if(reply.status=="ABSENT") { retire(value.handle.key);return }
        check(reply.status=="SUBMITTED") { reply.detail.ifBlank { reply.status } }
        entry.value=next;persistence.save(next);armDeadline(entry)
    }
    private fun update(entry:Entry,next:NotificationPublication,request:NotificationHostRequest):NotificationHostReply {
        persistence.save(next)
        fun pause() {
            uncertain[next.handle.key]=next
            runCatching { entry.release() }.onFailure(report)
        }
        val reply=try { port.exchange(next.handle.user,next.handle.publisher,request) }
        catch(t:Throwable) { pause();throw t }
        if(reply.status=="UNKNOWN") { pause();throw CapabilityUnavailable(reply.detail.ifBlank { "通知更新结果未知，已暂停自动更新" }) }
        if(reply.status !in setOf("SUBMITTED","ABSENT"))persistence.save(entry.value)
        return reply
    }
    fun callback(user:Int,publisher:NotificationPublisher,key:String,token:String,action:String,reply:String):CompletableFuture<String> {
        require(key.length<=128 && token.length<=128 && action.length<=64 && reply.length<=32768)
        val result=CompletableFuture<String>()
        enqueue(Runnable {
            try {
                check(!closed.get())
                if(uncertain.containsKey(key) || entries[key]==null)reconcile(publisher,user)
                val entry=entries[key] ?: throw CapabilityUnavailable("通知已结束或尚未恢复")
                val value=entry.value
                check(value.handle.user==user && value.handle.publisher==publisher && value.token==token && user.toLong()==host.executionScope()) { "通知回调已失效" }
                if(action=="dismiss") { retire(key);result.complete("DISMISSED");return@Runnable }
                // An old PendingIntent may outlive an externally cancelled notification.
                val present=port.exchange(user,publisher,NotificationHostRequest("LIST"))
                check(present.status=="SUBMITTED") { "无法核对通知是否仍存在" }
                if(present.keys[key]!=token) { retire(key);throw CapabilityUnavailable("通知已被移除或替换") }
                if(value.handle.node !in ownerNodes(value.handle.owner)) {
                    retire(key);throw CapabilityUnavailable("来源指令或通知节点已删除")
                }
                val steps=if(action=="body")value.source.bodyActions else value.source.buttons.singleOrNull { it.id==action }?.actions ?: error("按钮已失效")
                if(!entry.invoking.compareAndSet(false,true)) { result.complete("IN_FLIGHT");return@Runnable }
                val release=AutoCloseable { entry.invoking.set(false) }
                try {
                    result.complete(launch(value,steps,reply,release))
                    if(action=="body" && value.spec.autoCancel && !value.spec.ongoing && !value.spec.live) {
                        val removed=port.exchange(user,publisher,NotificationHostRequest("REMOVE",key=key,token=token))
                        if(removed.status in setOf("SUBMITTED","ABSENT"))retire(key)
                    }
                } catch(t:Throwable) { release.close();if(!result.isDone)throw t else report(t) }
            } catch(t:Throwable) { result.completeExceptionally(t) }
        });return result
    }
    fun restore(publisher:NotificationPublisher) {
        val user=host.executionScope().toInt()
        enqueue(Runnable { try { reconcile(publisher,user) } catch(t:Throwable) { report(t) }
            finally { if(entries.isEmpty() && uncertain.isEmpty())runCatching { stopObserving() }.onFailure(report) } })
    }
    private fun reconcile(publisher:NotificationPublisher,user:Int) {
        check(!closed.get());host.checkScope(user.toLong())
        observe(user)
        val present=port.exchange(user,publisher,NotificationHostRequest("LIST"))
        check(present.status=="SUBMITTED") { present.detail }
        val saved=persistence.load(user);require(saved.size<=256) { "通知恢复记录超过上限" }
        entries.values.filter { it.value.handle.user==user && it.value.handle.publisher==publisher &&
            present.keys[it.value.handle.key]!=it.value.token }.forEach { retire(it.value.handle.key,clearUncertain=false) }
        val owners=mutableMapOf<String,Set<String>>()
        saved.filter { it.handle.publisher==publisher }.forEach { value->
            val nodeExists=value.handle.node in owners.getOrPut(value.handle.owner) { ownerNodes(value.handle.owner) }
            if(present.keys[value.handle.key]==value.token && nodeExists) {
                val old=entries[value.handle.key]
                if(old==null || old.value!=value || uncertain.containsKey(value.handle.key)) {
                    require(ownedCount()<128 || entries.containsKey(value.handle.key) || uncertain.containsKey(value.handle.key)) { "活动通知达到上限" }
                    val entry=Entry(value);entries.put(value.handle.key,entry)?.release()
                    uncertain.remove(value.handle.key)
                    runCatching { subscribe(entry) }.onFailure(report)
                }
            } else if(entries[value.handle.key]?.value?.token==value.token)retire(value.handle.key)
            else persistence.remove(value)
        }
        uncertain.entries.removeIf { (_,v)->v.handle.user==user && v.handle.publisher==publisher }
        if(entries.isEmpty() && uncertain.isEmpty())stopObserving()
    }
    private fun ownerNodes(owner:String):Set<String> {
        val rule=if(host.data!=null)host.data!!.executableRule(owner) else host.snapshot().rules.find { it.id==owner }
        return rule?.let { NodeTree.walk(it.actions).filter { n->NotificationSpecs.providerOf(n) in NotificationSpecs.publishers }.map { n->n.id }.toSet() }.orEmpty()
    }
    fun rulesChanged(ids:Collection<String>) { enqueue(Runnable { safe {
        (entries.values.map { it.value }+uncertain.values).filter { ids.isEmpty() || it.handle.owner in ids }
            .distinctBy { it.handle.key }.groupBy { it.handle.owner }.forEach { (owner,values)->
                runCatching {
                    val nodes=ownerNodes(owner)
                    values.filter { it.handle.node !in nodes }.forEach { value->runCatching { retire(value.handle.key) }.onFailure(report) }
                }.onFailure(report)
            }
    } }) }
    private fun retire(key:String,clearUncertain:Boolean=true) {
        val removed=entries.remove(key)
        val pending=if(clearUncertain)uncertain.remove(key) else null
        try {
            removed?.release()
            if(removed!=null)persistence.remove(removed.value)
            if(pending!=null && pending!=removed?.value)persistence.remove(pending)
        } finally { if(clearUncertain && entries.isEmpty() && uncertain.isEmpty())stopObserving() }
    }
    fun reset() { enqueue(Runnable { safe { entries.values.forEach { it.release() };entries.clear();uncertain.clear();stopObserving() } }) }
    fun awaitClosed(timeoutMillis:Long):Boolean {
        val until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        return worker.awaitTermination(timeoutMillis,TimeUnit.MILLISECONDS) && deadlines.awaitTermination((until-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS)
    }
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        // terminated() releases references only after in-flight host calls have returned.
        worker.shutdown();deadlines.shutdown()
    }
}
