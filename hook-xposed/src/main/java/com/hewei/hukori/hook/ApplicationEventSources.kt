package com.hewei.hukori.hook

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.app.Notification
import android.service.notification.StatusBarNotification
import com.hewei.hukori.model.Providers
import com.hewei.hukori.model.ApplicationTriggers as A
import com.hewei.hukori.hook.ApplicationObservations as O
import com.hewei.hukori.hook.ApplicationEventStream.Stamp
import kotlinx.serialization.json.*
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

/** Sample-verified layouts. A single serial worker owns every app-state index. */
internal class ApplicationEventSources(private val loader: ClassLoader, private val context: Context?,
    private val user: () -> Int, private val revision: () -> Long,
    private val emit: (String, Int, Map<String,JsonElement>, Boolean, Long, Long) -> Unit,
    private val problem: (String,String?) -> Unit, private val acceptsUser: (Int, String) -> Boolean = { id, _ -> id == user() }) : AutoCloseable {
    companion object {
        fun dependencies(id: String) = ApplicationEventStream.dependencies(id)
    }
    private val stream=ApplicationEventStream(user,revision,emit,problem, acceptsUser = acceptsUser)
    private val selected get()=stream.selected
    private val ready=ConcurrentHashMap.newKeySet<String>()
    private fun healthy(group:String)=stream.healthy(group)
    val needsReset get()=stream.needsReset
    fun needsRestart(providers:Set<String>) = selected.isNotEmpty() && providers.intersect(A.ids).isEmpty()
    private val access = ApplicationSourceAccess(loader)
    private val identities=java.util.WeakHashMap<Any,Long>()
    private var nextIdentity=0L
    private val visibilityDirty=AtomicBoolean(false)
    private fun identity(obj: Any): Long = synchronized(identities) { identities.getOrPut(obj) {++nextIdentity} }
    private fun stamp(group:String)=stream.stamp(group)
    private fun invalid(group:String,message:String)=stream.invalid(group,message)
    private fun send(stamp:Stamp,cost:Int=0,action:O.()->List<O.Event>)=stream.send(stamp,cost,action)
    fun configure(providers:Set<String>) {
        stream.configure(providers)
        access.prepare(selected.flatMap(::dependencies).filter {it in ApplicationSourceContracts.groups}.toSet())
    }
    fun diagnostics()=stream.diagnostics()
    fun failure(id:String)=stream.failure(id)
    private fun type(name: String) = access.type(name)
    private fun get(obj: Any, name: String): Any? = access.get(obj, name)
    private fun call(obj: Any, name: String): Any? = access.call(obj, name)
    private fun target(group: String, role: String): Method = access.method(group, role)
    private fun service(name: String): Any = requireNotNull(type("android.os.ServiceManager").getMethod("getService",String::class.java).invoke(null,name)) {"系统服务不可用：$name"}
    private fun globalLock() = requireNotNull(get(service("window"),"mGlobalLock"))
    private fun observer(group: String, capture: (Any?,Array<Any?>) -> Any?, finish: (Any?,Array<Any?>,Any?,Any?) -> Unit) = object:SystemEventSources.Observer {
        override fun before(receiver: Any?,args:Array<Any?>):Any? = if(group in ready && healthy(group)) try { stamp(group) to capture(receiver,args) }
            catch(t:Throwable) {invalid(group,"应用事件采集失败：${t.javaClass.simpleName}，请重新加载规则");throw t} else null
        override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
            @Suppress("UNCHECKED_CAST") val captureState=state as? Pair<Stamp,Any?> ?: return
            if(error==null && stream.owns(captureState.first)) {
                val previous=activeStamp.get();activeStamp.set(captureState.first)
                try {finish(receiver,args,captureState.second,result)}
                catch(t:Throwable) {invalid(group,"应用事件采集失败：${t.javaClass.simpleName}，请重新加载规则");throw t}
                finally {if(previous==null)activeStamp.remove() else activeStamp.set(previous)}
            }
        }
    }
    private val activeStamp=ThreadLocal<Stamp>()
    private fun send(cost: Int = 0, action: O.() -> List<O.Event>) = send(requireNotNull(activeStamp.get()),cost,action)
    private fun seed(group: String, action: O.() -> Unit) = send(stamp(group)) {action();emptyList()}
    private fun activate(group:String, handles:MutableList<AutoCloseable>, lock:Any, snapshot:()->Unit) {
        synchronized(lock) {snapshot();ready.add(group)}
        handles+=AutoCloseable {ready.remove(group);stream.retire(group)}
    }
    fun install(group:String,handles:MutableList<AutoCloseable>,add:(Method,SystemEventSources.Observer)->AutoCloseable) {
        access.requireReady(group)
        stream.begin(group)
        val guardedAdd: (Method,SystemEventSources.Observer)->AutoCloseable = { method, delegate ->
            add(method,object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any? = try {delegate.before(receiver,args)} catch(t:Throwable) {
                    stream.captureFailed(group,"应用事件采集失败：${t.javaClass.simpleName}，请重新加载规则");null
                }
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    try {delegate.after(receiver,args,state,result,error)} catch(t:Throwable) {
                        stream.captureFailed(group,"应用事件采集失败：${t.javaClass.simpleName}，请重新加载规则")
                    }
                }
                override fun cancelled(state: Any?) {
                    try { delegate.cancelled(state) } catch (t: Throwable) {
                        stream.captureFailed(group,"应用事件取消清理失败：${t.javaClass.simpleName}")
                    }
                }
            })
        }
        when(group) {
            A.ACTIVITY -> activities(handles,guardedAdd)
            A.PROCESS -> processes(handles,guardedAdd)
            A.NOTIFICATION -> notifications(handles,guardedAdd)
            A.TASK -> tasks(handles,guardedAdd)
            A.WINDOW_FOCUS -> windows(handles,guardedAdd)
            A.AUDIO_FOCUS -> focus(handles,guardedAdd)
            A.PLAYBACK -> playback(handles,guardedAdd)
            A.PACKAGE -> packages(handles,guardedAdd)
            else -> error("未知应用事件来源：$group")
        }
    }
    private fun activitySnapshot(record:Any):O.Activity? =
        ApplicationSourceSnapshots.activity(record,::get,::call,::identity)
    private fun allActivities(root:Any):List<O.Activity> {
        if (access.layout(A.ACTIVITY)=="activity-container") return ApplicationSourceSnapshots.legacyActivities(root,::get,::activitySnapshot)
        val rows=ArrayList<O.Activity>()
        target(A.ACTIVITY,"forAllActivities")
            .invoke(root,Consumer<Any> {check(rows.size<8192){"Activity 基线超出条数预算"};activitySnapshot(it)?.let(rows::add)})
        return rows
    }
    private fun activities(h:MutableList<AutoCloseable>,add:(Method,SystemEventSources.Observer)->AutoCloseable) {
        val group=A.ACTIVITY
        val state=observer(group,{r,_->activitySnapshot(requireNotNull(r))}) {r,_,before,_ ->
            val old=before as? O.Activity;val after=activitySnapshot(requireNotNull(r)) ?: return@observer
            val row=if(old==null)after else after.copy(display=after.display.takeIf {it>=0} ?: old.display, task=after.task.takeIf {it>=0} ?: old.task)
            if(old?.state!=row.state) {visibilityDirty.set(true);send {activity(row)}}
        }
        h+=add(target(group,"setState"),state)
        val token=target(group,"forTokenLocked")
        h+=add(target(group,"activityResumedLocked"),observer(group,{_,args->token.invoke(null,args[0])}) {_,_,record,_ ->
            val row=record?.let(::activitySnapshot) ?: return@observer;send {activity(row,true)}
        })
        h+=add(target(group,"activityStopped"),observer(group,{_,_->null}) {r,_,_,_->
            val row=activitySnapshot(requireNotNull(r)) ?: return@observer;send {activity(row,stoppedAcknowledged=true)}
        })
        h+=add(target(group,"displayRemoved"),observer(group,{r,_->get(requireNotNull(r),"mDisplayId")}) {_,_,old,_->
            val display=old as Int;send {removeDisplayActivities(display);visibilityCommitted()}
        })
        h+=add(target(group,"setVisible"),observer(group,{_,_->null}) {r,_,_,_ ->val row=activitySnapshot(requireNotNull(r)) ?: return@observer;visibilityDirty.set(true);send {activity(row,lifecycle=false)}})
        h+=add(target(group,"removeImmediately"),observer(group,{r,_->identity(requireNotNull(r))}) {_,_,old,_ ->visibilityDirty.set(true);send {removeActivity(old as Long);emptyList()}})
        h+=add(target(group,"performSurfacePlacement"),observer(group,{_,_->null}) {_,_,_,_->if(A.VISIBILITY in selected && visibilityDirty.getAndSet(false))send {visibilityCommitted()}})
        activate(group,h,globalLock()) {val rows=allActivities(requireNotNull(get(service("activity_task"),"mRootWindowContainer")));seed(group){seedActivities(rows)}}
    }
    private fun processSnapshot(record:Any):O.Process? {
        val info=get(record,"info") as? ApplicationInfo ?: return null
        val names=linkedSetOf(info.packageName)
        if(access.hasMethod(A.PROCESS,"forEachPackage")) {
            val packages=get(record,"mPkgList") ?: return null
            target(A.PROCESS,"forEachPackage").invoke(packages,Consumer<String> {check(names.size<256 || it in names){"进程包成员超出快照预算"};names.add(it)})
        } else {
            val packages=call(record,"getPackageList") as? Array<*>
            check((packages?.size ?: 0)<=256){"进程包成员超出快照预算"}
            packages?.forEach { names.add(it as String) }
        }
        return O.Process(get(record,"uid") as Int,call(record,"getPid") as Int,call(record,"getStartSeq") as Long,
            info.uid/100000,get(record,"processName") as String,info.packageName,names)
    }
    private fun processes(h:MutableList<AutoCloseable>,add:(Method,SystemEventSources.Observer)->AutoCloseable) {
        val group=A.PROCESS
        val cleanup=ApplicationSourceSnapshots.ProcessCleanup<O.Process>()
        h+=add(target(group,"handleProcessStartedLocked"),observer(group,{_,_->null}) {_,args,_,result->
            if(result==true) {val row=processSnapshot(requireNotNull(args[0])) ?: return@observer;send {processStarted(row)}}
        })
        if(access.layout(group)=="process-fields-cleanup") {
            data class Capture(val stamp:Stamp,val ticket:ApplicationSourceSnapshots.ProcessCleanup.Ticket<O.Process>)
            h+=add(target(group,"noteProcessDiedLocked"),object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any? {
                    if(group !in ready || !healthy(group))return null
                    val record=requireNotNull(args[0]);val token=stamp(group)
                    return Capture(token,cleanup.enter(record){processSnapshot(record)})
                }
                override fun cancelled(state:Any?) { (state as? Capture)?.let {cleanup.leave(it.ticket)} }
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    val capture=state as? Capture ?: return
                    if(!cleanup.leave(capture.ticket) || !stream.owns(capture.stamp))return
                    if(error!=null) {invalid(group,"进程清理异常，退出结果未知，请重新加载规则");return}
                    // Cleanup can zero PID/reset packages or retain the record for a new start.
                    // Its boolean result describes restart retention, not whether the old process died.
                    capture.ticket.before?.let { row -> send(capture.stamp){processStopped(row)} }
                }
            })
        } else h+=add(target(group,"noteProcessDiedLocked"),observer(group,{_,args->processSnapshot(requireNotNull(args[0]))}) {_,_,old,_->
            val row=old as? O.Process ?: return@observer;send {processStopped(row)}
        })
        val membership=observer(group,{_,_->null}) {r,_,_,_->
            if(cleanup.contains(requireNotNull(r)))return@observer
            val row=processSnapshot(requireNotNull(r)) ?: return@observer
            if(row.pid>0)send {processMembership(row)}
        }
        h+=add(target(group,"addPackage"),membership)
        h+=add(target(group,"resetPackageList"),membership)
        val am=service("activity")
        activate(group,h,am) {
            val processList=requireNotNull(get(am,"mProcessList"))
            val map=call(requireNotNull(get(processList,"mProcessNames")),"getMap") as Map<*,*>
            val rows=ArrayList<O.Process>()
            map.values.filterIsInstance<android.util.SparseArray<*>>().forEach { values ->
                for(i in 0 until values.size()) {
                    check(rows.size<8192){"进程基线超出快照预算"}
                    values.valueAt(i)?.let(::processSnapshot)?.let(rows::add)
                }
            }
            seed(group){seedProcesses(rows)}
        }
    }
    private fun taskSnapshot(task:Any):O.Task? {
        val intent=call(task,"getBaseIntent") as? Intent ?: return null
        val pkg=intent.component?.packageName ?: intent.`package` ?: return null
        return O.Task(O.Owner(pkg,get(task,"mUserId") as Int),get(task,"mTaskId") as Int)
    }
    private fun tasks(h:MutableList<AutoCloseable>,add:(Method,SystemEventSources.Observer)->AutoCloseable) {
        val group=A.TASK
        h+=add(target(group,"notifyTaskAdded"),observer(group,{_,args->taskSnapshot(requireNotNull(args[0]))}) {_,_,old,_->
            val row=old as? O.Task ?: return@observer;send {taskAdded(row);emptyList()}
        })
        h+=add(target(group,"notifyTaskRemoved"),observer(group,{_,args->taskSnapshot(requireNotNull(args[0]))}) {r,args,old,_->
            val row=old as? O.Task ?: return@observer
            // A reorder/reentrant notification for a still-present task is not removal.
            if((get(requireNotNull(r),"mTasks") as List<*>).contains(args[0]))return@observer
            send {taskRemoved(row)}
        })
        activate(group,h,globalLock()) {
            val recent=requireNotNull(get(service("activity_task"),"mRecentTasks"))
            val tasks=get(recent,"mTasks") as List<*>;check(tasks.size<=8192){"最近任务基线超出快照预算"}
            val rows=tasks.filterNotNull().mapNotNull(::taskSnapshot);seed(group){seedTasks(rows)}
        }
    }
    private fun windowOwner(display:Any):O.Owner? {
        val window=get(display,"mCurrentFocus") ?: return null
        val pkg=call(window,"getOwningPackage") as? String ?: return null
        return O.Owner(pkg,(call(window,"getOwningUid") as Int)/100000)
    }
    private fun windows(h:MutableList<AutoCloseable>,add:(Method,SystemEventSources.Observer)->AutoCloseable) {
        val group=A.WINDOW_FOCUS
        h+=add(target(group,"updateFocusedWindowLocked"),observer(group,{r,_->windowOwner(requireNotNull(r))}) {r,_,old,_->
            val display=requireNotNull(r);val owner=windowOwner(display);val id=get(display,"mDisplayId") as Int
            if(old!=owner)send {window(id,owner)}
        })
        h+=add(target(group,"removeImmediately"),observer(group,{r,_->get(requireNotNull(r),"mDisplayId")}) {_,_,old,_->
            val display=old as Int;send {window(display,null)}
        })
        activate(group,h,globalLock()) {
            val root=requireNotNull(get(service("window"),"mRoot"))
            val displays=get(root,"mChildren") as List<*>;check(displays.size<=8192){"显示器基线超出快照预算"}
            val rows=displays.filterNotNull().associate {get(it,"mDisplayId") as Int to windowOwner(it)}
            seed(group){seedWindows(rows)}
        }
    }
    data class PackageCapture(val owner:O.Owner,val kind:String,val version:Long?,val generation:Long,val revision:Long,val nanos:Long,val captureUser:Int = owner.userId)
    @Volatile private var packageInitializing = false
    @Volatile private var packageBroadcastLock: Any? = null
    private val pendingPackages = ArrayList<PackageCapture>()
    fun wantsBroadcast(action:String) = A.PACKAGE in selected && action in setOf(Intent.ACTION_PACKAGE_ADDED,Intent.ACTION_PACKAGE_REMOVED,Intent.ACTION_PACKAGE_REPLACED)
    fun capturePackage(intent:Intent,senderUid:Int):PackageCapture? {
        if((A.PACKAGE !in ready && !packageInitializing) || !wantsBroadcast(intent.action.orEmpty()) || senderUid!=1000 || intent.data?.scheme!="package")return null
        val lock=packageBroadcastLock ?: return null
        if(!Thread.holdsLock(lock)) {invalid(A.PACKAGE,"包广播未持有已核对的 AMS 锁");return null}
        val pkg=intent.data?.schemeSpecificPart?.takeIf {it.length in 1..256} ?: return null
        val uid=intent.getIntExtra(Intent.EXTRA_UID,-1);if(uid<0 || !acceptsUser(uid/100000, A.PACKAGE))return null
        val replacing=intent.getBooleanExtra(Intent.EXTRA_REPLACING,false)
        val kind=when(intent.action) {Intent.ACTION_PACKAGE_ADDED->if(replacing)return null else "INSTALLED";Intent.ACTION_PACKAGE_REMOVED->if(replacing)"REPLACING" else "UNINSTALLED";Intent.ACTION_PACKAGE_REPLACED->"UPDATED";else->return null}
        val stamp=stamp(A.PACKAGE)
        // Standard package broadcasts do not promise a version snapshot. Never query a later version and call it event data.
        val version: Long? = null
        return PackageCapture(O.Owner(pkg,uid/100000),kind,version,stamp.generation,stamp.revision,stamp.nanos,stamp.user)
    }
    fun packageBroadcast(capture: PackageCapture) = synchronized(this) {
        if (packageInitializing) {
            if (pendingPackages.size >= 256) invalid(A.PACKAGE, "包事件初始化队列已满，请重新加载规则")
            else pendingPackages += capture
        } else deliverPackage(capture)
    }
    private fun deliverPackage(capture: PackageCapture) = send(Stamp(A.PACKAGE,capture.generation,capture.revision,capture.nanos,capture.captureUser)) {
        packageChanged(capture.owner,capture.kind,capture.version)
    }
    private fun packages(h:MutableList<AutoCloseable>,add:(Method,SystemEventSources.Observer)->AutoCloseable) {
        val bindings=PackageBroadcastBindings(loader)
        h+=bindings
        bindings.methods.forEach { method ->
            h+=add(method,PackageBroadcastObserver(method.name.startsWith("replace"), capture={record ->
                if(A.PACKAGE !in selected || !healthy(A.PACKAGE))return@PackageBroadcastObserver null
                val sourceUser=bindings.get(record,"userId") as Int
                if(sourceUser>=0 && !acceptsUser(sourceUser, A.PACKAGE))return@PackageBroadcastObserver null
                capturePackage(bindings.get(record,"intent") as Intent,bindings.get(record,"callingUid") as Int)
            },enqueueTime={bindings.get(it,"enqueueClockTime") as Long},publish=::packageBroadcast))
        }
        // Broadcast observation is installed first. Buffer real changes while PM constructs the one-off baseline.
        val broadcastLock=service("activity")
        synchronized(broadcastLock) {
            synchronized(this) { pendingPackages.clear();packageBroadcastLock=broadcastLock;packageInitializing=true }
        }
        try {
            val sourceUser=user()
            val pm=requireNotNull(context).packageManager
            @Suppress("UNCHECKED_CAST") val packages=target(A.PACKAGE,"getInstalledPackagesAsUser").invoke(pm,0,sourceUser) as List<PackageInfo>
            check(packages.size<=8192) { "应用安装基线超出容量" }
            val rows=packages.associate {O.Owner(it.packageName,sourceUser) to (null as Long?)}
            // Every accepted-broadcast callback runs under AMS. Holding that same lock here
            // also drains an invocation captured before PM's return but accepted afterwards.
            synchronized(broadcastLock) {
                activate(A.PACKAGE,h,this) {
                    check(sourceUser==user() && healthy(A.PACKAGE)) { "应用安装基线已失效" }
                    val pending=pendingPackages.toList()
                    seed(A.PACKAGE){seedVersions(rows,pending.map { it.owner to it.kind })}
                    pending.forEach(::deliverPackage)
                    pendingPackages.clear();packageInitializing=false
                }
            }
        } finally { synchronized(this) { packageInitializing=false;pendingPackages.clear() } }
    }

    private fun noticeSnapshot(record:Any):O.Notice? {
        val sbn=call(record,"getSbn") as? StatusBarNotification ?: return null
        check(sbn.key.length<=8192 && sbn.packageName.length<=256) { "通知身份超出快照预算" }
        val notification=sbn.notification
        var truncated=false
        fun text(value:Any?,limit:Int):String? {
            val supported=value==null || value is String || value is android.text.SpannedString || value is android.text.SpannableString
            if(!supported){truncated=true;return null}
            val content=(value as? CharSequence)?.let {if(it.length>limit)truncated=true;it.subSequence(0,minOf(it.length,limit)).toString()}
            return content
        }
        fun extra(key:String):Any? = runCatching {notification.extras?.getCharSequence(key)}.getOrElse {truncated=true;null}
        val title=text(extra(Notification.EXTRA_TITLE),2048)
        val body=text(extra(Notification.EXTRA_TEXT) ?: extra(Notification.EXTRA_BIG_TEXT),8192)
        val tag=text(sbn.tag,1024);val channel=text(notification.channelId,1024)
        return O.Notice(sbn.key,identity(record),O.Owner(sbn.packageName,if(sbn.userId>=0)sbn.userId else user()),sbn.id,tag,channel,title,body,
            notification.flags and Notification.FLAG_ONGOING_EVENT!=0,notification.flags and Notification.FLAG_FOREGROUND_SERVICE!=0,truncated)
    }
    private data class NoticeDraft(val row:O.Notice,val old:O.Notice?)
    private data class Posting(val stamp:Stamp,val nms:Any,val rows:MutableList<NoticeDraft> = ArrayList())
    private val posting=ThreadLocal<java.util.ArrayDeque<Posting>>()
    private fun finishPosting(frame: Posting) {
        val stack=posting.get() ?: return
        try { check(stack.pop()===frame) } finally { if(stack.isEmpty())posting.remove() }
    }
    private fun notifications(h:MutableList<AutoCloseable>,add:(Method,SystemEventSources.Observer)->AutoCloseable) {
        val group=A.NOTIFICATION;val binder=service("notification")
        val nms=if(type("com.android.server.notification.NotificationManagerService").isInstance(binder))binder else binder.javaClass.getDeclaredField("this\$0").apply {
            check(type.name == "com.android.server.notification.NotificationManagerService");isAccessible=true
        }.get(binder).let(::requireNotNull)
        check(type("com.android.server.notification.NotificationManagerService").isInstance(nms))
        val lock=requireNotNull(get(nms,"mNotificationLock"))
        h+=add(target(group,"post"),object:SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any? {
                if(group !in ready || !healthy(group))return null
                val frame=Posting(stamp(group),requireNotNull(get(requireNotNull(receiver),"this\$0")))
                posting.get().let {it ?: java.util.ArrayDeque<Posting>().also(posting::set)}.push(frame)
                return frame
            }
            override fun cancelled(state: Any?) { (state as? Posting)?.let(::finishPosting) }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                val frame=state as? Posting ?: return
                finishPosting(frame)
                if(error!=null || result==false)return
                synchronized(lock) {
                    val active=get(frame.nms,"mNotificationsByKey") as Map<*,*>
                    frame.rows.forEach {draft ->
                        if(active[draft.row.key]?.let(::identity)==draft.row.identity) {
                            val cost=draft.row.characters+(draft.old?.characters ?: 0)
                            send(frame.stamp,cost) {posted(draft.row,draft.old)}
                        }
                    }
                }
            }
        })
        fun record(updated:Boolean)=object:SystemEventSources.Observer {
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                if(error!=null)return
                val frame=posting.get()?.peek() ?: return
                val row=noticeSnapshot(requireNotNull(args[0])) ?: return
                check(frame.rows.size<8){"单次通知发布记录超出预算"}
                frame.rows+=NoticeDraft(row,if(updated)args[1]?.let(::noticeSnapshot) else null)
            }
        }
        h+=add(target(group,"registerPostedByApp"),record(false))
        h+=add(target(group,"registerUpdatedByApp"),record(true))
        h+=add(target(group,"cancelNotificationLocked"),
            observer(group,{_,args->noticeSnapshot(requireNotNull(args[0]))}) {_,args,before,_ ->
                val row=before as? O.Notice ?: return@observer
                synchronized(lock) {
                    val current=(get(nms,"mNotificationsByKey") as Map<*,*>)[row.key]
                    if(current==null || identity(current)!=row.identity)send(row.characters) {removed(row,args[2] as Int)}
                }
            })
        activate(group,h,lock) {
            val records=get(nms,"mNotificationList") as List<*>;check(records.size<=4096){"通知基线超出条数预算"}
            var characters=0
            val rows=records.filterNotNull().mapNotNull {record -> noticeSnapshot(record)?.also {row ->
                characters+=row.characters
                check(characters<=4_194_304){"通知基线超出内容预算"}
            } }
            seed(group){seedNotices(rows)}
        }
    }
    private fun focusSnapshot(request:Any,value:Int?):O.Focus? {
        val pkg=get(request,"mPackageName") as? String ?: return null
        val uid=get(request,"mCallingUid") as Int
        val client=get(request,"mClientId") as String
        check(client.length<=4096 && pkg.length<=256) { "焦点身份超出快照预算" }
        return O.Focus(O.Owner(pkg,uid/100000),uid,client,value)
    }
    private fun focusState(request:Any) = (get(request,"mFocusLossReceived") as Int).let {if(it==0)get(request,"mFocusGainRequest") as Int else it}
    private val focusReleaseCause=ThreadLocal<String>()
    private data class FocusRelease(val stamp:Stamp,val row:O.Focus,val reason:String)
    private val focusReplacements=FocusRequestReplacements<FocusRelease>()
    private fun focus(h:MutableList<AutoCloseable>,add:(Method,SystemEventSources.Observer)->AutoCloseable) {
        val group=A.AUDIO_FOCUS
        h+=add(target(group,"requestAudioFocus"),object:SystemEventSources.Observer {
            override fun before(receiver:Any?,args:Array<Any?>):Any? {
                if(group !in ready || !healthy(group))return null
                focusReplacements.begin();return true
            }
            override fun cancelled(state: Any?) { if(state==true)focusReplacements.end() }
            override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                if(state!=true)return
                focusReplacements.end().forEach {release->send(release.stamp){releaseFocus(release.row,release.reason)}}
            }
        })
        h+=add(target(group,"handleFocusGainFromRequest"),observer(group,{_,_->null}) {r,args,_,_->
            if(args[0]==1) {val row=focusSnapshot(requireNotNull(r),get(r,"mFocusGainRequest") as Int) ?: return@observer;focusReplacements.granted(row.key);send {focus(row,"GRANTED")}}
        })
        h+=add(target(group,"handleFocusGain"),observer(group,{_,_->null}) {r,args,_,_->
            val row=focusSnapshot(requireNotNull(r),args[0] as Int) ?: return@observer;focusReplacements.granted(row.key);send {focus(row,"GAIN")}
        })
        h+=add(target(group,"handleFocusLoss"),observer(group,{r,_->focusState(requireNotNull(r))}) {r,args,before,_->
            val state=focusState(requireNotNull(r));if(state==before || state!=args[0])return@observer
            val row=focusSnapshot(r,state) ?: return@observer;send {focus(row,"LOSS")}
        })
        h+=add(target(group,"dispatchFocusChange"),observer(group,{r,_->focusState(requireNotNull(r))}) {r,args,before,result->
            val value=args[0] as Int
            if(value!=0 && (result==1 || value<0 && focusState(requireNotNull(r))!=before)) {
                val row=focusSnapshot(requireNotNull(r),value) ?: return@observer;send {focus(row,"POLICY")}
            }
        })
        h+=add(target(group,"release"),observer(group,{r,_->focusSnapshot(requireNotNull(r),focusState(r))}) {_,_,before,_->
            val row=before as? O.Focus ?: return@observer;val cause=focusReleaseCause.get() ?: "RELEASED"
            val release=FocusRelease(requireNotNull(activeStamp.get()),row,cause)
            if(!focusReplacements.defer(row.key,release))send {releaseFocus(row,cause)}
        })
        listOf("removeFocusStackEntryOnDeath","removeFocusEntryForExtPolicyOnDeath").forEach { name ->
            h+=add(target(group,name),object:SystemEventSources.Observer {
                override fun before(receiver:Any?,args:Array<Any?>):Any? {
                    val previous=focusReleaseCause.get();focusReleaseCause.set("PROCESS_DIED");return previous
                }
                override fun cancelled(state: Any?) {
                    if(state==null)focusReleaseCause.remove() else focusReleaseCause.set(state as String)
                }
                override fun after(receiver:Any?,args:Array<Any?>,state:Any?,result:Any?,error:Throwable?) {
                    if(state==null)focusReleaseCause.remove() else focusReleaseCause.set(state as String)
                }
            })
        }
        val control=requireNotNull(get(service("audio"),"mMediaFocusControl"));val lock=requireNotNull(get(control,"mAudioFocusLock"))
        activate(group,h,lock) {
            val stack=get(control,"mFocusStack") as List<*>
            val multi=if(access.layout(group)=="focus-stack-only")emptyList<Any>() else get(control,"mMultiAudioFocusList") as List<*>
            check(stack.size+multi.size<=8192){"焦点基线超出快照预算"}
            val rows=stack.mapIndexedNotNull {index,request ->
                if(request==null)return@mapIndexedNotNull null
                val loss=get(request,"mFocusLossReceived") as Int
                if(loss==0 && index!=stack.lastIndex)null else focusSnapshot(request,focusState(request))
            } + multi.filterNotNull().mapNotNull {focusSnapshot(it,focusState(it))}
            seed(group){seedFocus(rows)}
        }
    }
    private fun playerSnapshot(configuration:Any) = O.Player(call(configuration,"getPlayerInterfaceId") as Int,call(configuration,"getClientUid") as Int,
        call(configuration,"getClientPid") as Int,call(configuration,"getPlayerState") as Int)
    private fun playback(h:MutableList<AutoCloseable>,add:(Method,SystemEventSources.Observer)->AutoCloseable) {
        val group=A.PLAYBACK;val monitor=requireNotNull(get(service("audio"),"mPlaybackMonitor"));val lock=requireNotNull(get(monitor,"mPlayerLock"))
        fun players()=get(monitor,"mPlayers") as Map<*,*>
        h+=add(target(group,"handleStateEvent"),observer(group,{_,_->null}) {r,_,_,result ->
            if(result==true) synchronized(lock) {
                val config=requireNotNull(r);val row=playerSnapshot(config)
                if(players()[row.id]===config)send {player(row)}
            }
        })
        h+=add(target(group,"releasePlayer"),observer(group,{_,args->synchronized(lock){players()[args[0]]?.let(::playerSnapshot)}}) {_,_,before,_->
            val row=before as? O.Player ?: return@observer
            synchronized(lock) {if(players()[row.id]==null)send {player(row.copy(state=0))}}
        })
        activate(group,h,lock) {val current=players();check(current.size<=8192){"播放器基线超出快照预算"};val rows=current.values.filterNotNull().map(::playerSnapshot);seed(group){seedPlayers(rows)}}
    }
    override fun close() {
        synchronized(this){packageInitializing=false;pendingPackages.clear();packageBroadcastLock=null}
        ready.clear()
        stream.close()
        synchronized(identities){identities.clear()}
        access.close()
    }
}
