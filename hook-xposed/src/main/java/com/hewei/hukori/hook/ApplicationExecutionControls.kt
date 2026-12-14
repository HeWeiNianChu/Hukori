package com.hewei.hukori.hook

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.Bundle
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.InvocationTargetException
import java.util.function.Consumer

/** Exact, prepared AOSP contracts. No new hooks, polling, delays or borrowed-service shutdown. */
internal class ApplicationExecutionControls(
    private val context: Context, private val access: SystemControlAccess,
    private val user: Int, private val processDomain: Boolean,
) : SystemControlBinding {
    private val service = access.service(if(processDomain) "activity" else "activity_task",
        if(processDomain) "android.app.IActivityManager" else "android.app.IActivityTaskManager")
    private val reader: Reader
    init {
        try { reader = if(processDomain) Processes(service.api) else Activities(service.api) }
        catch(t: Throwable) {
            val unavailable=CapabilityUnavailable("应用能力契约不可用：${t.message}",t)
            try { service.close() }
            catch(cleanup:Throwable) { unavailable.addSuppressed(cleanup);throw ControlBindingFailure(service,unavailable) }
            throw unavailable
        }
    }
    override val valid get() = service.valid
    override fun close() = service.close()
    override fun execute(plan: SystemControlPlan, token: RunToken): Any = reader.execute(plan,token)
    override fun sampleKey(plan: SystemControlPlan): Any = ApplicationCapabilities.sampleKey(plan)
    override fun read(plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        try {
            // The controller calls read on its bounded worker lane. Only detached immutable
            // snapshots cross siblings; PackageManager resolution never runs in matches().
            val sample = token.applicationSamples.getOrPut(this) { reader.snapshot(token) }
            return when(sample) {
                is ApplicationProcessSnapshot -> ApplicationMatching.match(plan) { pkg ->
                    val process = if(plan.provider == ApplicationCapabilities.PROCESS_RUNNING) {
                        if(plan.text("processName").isBlank()) token.applicationSamples.getOrPut(this to pkg) {
                            context.packageManager.getApplicationInfo(pkg,0).processName ?: pkg
                        } as String else ApplicationCapabilities.processName(pkg,plan.text("processName").trim())
                    } else null
                    sample.running(user,pkg,process)
                }
                is ApplicationVisibilitySnapshot -> ApplicationMatching.match(plan) { pkg -> sample.visible(user,pkg,plan.text("display") == "ALL") }
                else -> throw CapabilityUnavailable("应用状态来源不完整")
            }
        } catch(t: Throwable) {
            if(t is java.util.concurrent.CancellationException || t is DeadlineExceeded) throw t
            throw CapabilityUnavailable("应用状态读取不可用：${unwrap(t).message}")
        }
    }
    override fun matches(plan: SystemControlPlan, value: Any): Boolean = value as Boolean
    private interface Reader {
        fun execute(plan: SystemControlPlan, token: RunToken): Any
        fun snapshot(token: RunToken): Any
    }
    private inner class Processes(private val ams: Any) : Reader {
        private val record = access.type("com.android.server.am.ProcessRecord")
        private val info = field(record,"info",ApplicationInfo::class.java)
        private val uid = field(record,"uid",Int::class.javaPrimitiveType!!)
        private val name = field(record,"processName",String::class.java)
        private val pid = getter(record,"getPid","pid",Int::class.javaPrimitiveType!!)
        private val killed = getter(record,"isKilled","killed",Boolean::class.javaPrimitiveType!!)
        private val pending by lazy { getter(record,"isPendingStart","pendingStart",Boolean::class.javaPrimitiveType!!) }
        private val packages = ApplicationProcessPackages(record)
        private val sdkClient = optionalField(record,"sdkSandboxClientAppPackage",String::class.java)
        private val pids by lazy { field(ams.javaClass,"mPidsSelfLocked").get(ams) ?: error("PID 索引缺失") }
        private val size by lazy { method(pids.javaClass,"size",Int::class.javaPrimitiveType!!) }
        private val at by lazy { method(pids.javaClass,"valueAt",null,Int::class.javaPrimitiveType!!) }
        private val list by lazy { field(ams.javaClass,"mProcessList").get(ams) ?: error("进程表缺失") }
        private val dying by lazy { optionalField(list.javaClass,"mDyingProcesses")?.get(list) }
        private val dyingLookup by lazy { dying?.let { method(it.javaClass,"get",null,String::class.java,Int::class.javaPrimitiveType!!) } }
        private val hosting by lazy { access.type("com.android.server.am.HostingRecord") }
        private val emptyHosting by lazy { hosting.getConstructor(String::class.java).newInstance("") }
        private val calls by lazy { ApplicationProcessCalls(ams,list,record,ApplicationInfo::class.java,hosting) }
        override fun snapshot(token: RunToken): ApplicationProcessSnapshot {
            // Resolve accessors before taking service locks, not while traversing live records.
            val pidIndex=pids;val countMethod=size;val valueAt=at
            val budget=ApplicationSnapshotBudget()
            val rows = synchronized(ams) {
            synchronized(pidIndex) {
                val count = countMethod.invoke(pidIndex) as Int
                require(count in 0..8192) { "进程数量超过预算" }
                (0 until count).mapNotNull { index ->
                    token.check()
                    val row = valueAt.invoke(pidIndex,index) ?: error("PID 记录缺失")
                    val actualPid = pid(row) as Int
                    if(actualPid <= 0 || killed(row) as Boolean) return@mapNotNull null
                    val app = info.get(row) as ApplicationInfo
                    val members = packages.names(row)
                    require(members.size <= 256) { "进程包归属超过预算" }
                    val belonging = members.toSet() + app.packageName + listOfNotNull(sdkClient?.get(row) as? String)
                    val processName=name.get(row) as String
                    budget.process(processName,belonging)
                    ApplicationProcess(processName,(uid.get(row) as Int)/100000,actualPid,belonging)
                }
            }
            }
            return ApplicationProcessSnapshot(rows)
        }
        override fun execute(plan: SystemControlPlan, token: RunToken): Any {
            val route=calls
            val pendingAccess=pending
            val pkg = ApplicationCapabilities.packages(plan).single()
            val pm = context.packageManager
            val installed = pm.getPackageInfo(pkg,PackageManager.GET_ACTIVITIES or PackageManager.GET_RECEIVERS or PackageManager.GET_SERVICES or PackageManager.GET_PROVIDERS)
            val app = requireNotNull(installed.applicationInfo) { "应用未安装" }
            require(app.uid / 100000 == user && app.enabled) { "应用用户不匹配或已停用" }
            val target = if(plan.text("processName").isBlank())app.processName ?: pkg else ApplicationCapabilities.processName(pkg,plan.text("processName").trim())
            require(installed.activities.orEmpty().size.toLong()+installed.receivers.orEmpty().size+
                installed.providers.orEmpty().size+installed.services.orEmpty().size <= 8192) { "应用组件数量超过预算" }
            val ordinary = HashSet<String>().apply {
                add(app.processName ?: pkg)
                (installed.activities.orEmpty().asList()+installed.receivers.orEmpty().asList()+installed.providers.orEmpty().asList()).forEach { if(it.enabled)add(it.processName ?: app.processName ?: pkg) }
                installed.services.orEmpty().filter { it.enabled && it.flags and (ServiceInfo.FLAG_ISOLATED_PROCESS or ServiceInfo.FLAG_USE_APP_ZYGOTE) == 0 }.forEach { add(it.processName ?: app.processName ?: pkg) }
            }
            require(target in ordinary) { "进程必须是应用声明的普通进程；隔离进程和 SDK 沙箱不能直接启动" }
            val hostingRecord = emptyHosting
            val dyingIndex=dying;val dyingMethod=dyingLookup
            token.check()
            return synchronized(ams) {
                token.check()
                val old = route.existing(target,app.uid)
                if(dyingIndex != null && dyingMethod!!.invoke(dyingIndex,target,app.uid) != null || old != null && killed(old) as Boolean)
                    throw CapabilityUnavailable("进程正在退出，本动作不会重启或终止它")
                val belongs=old != null && ((info.get(old) as ApplicationInfo).packageName==pkg ||
                    pkg in packages.names(old))
                if(old != null && belongs && (pid(old) as Int > 0 || pendingAccess(old) as Boolean)) {
                    receipt(pkg,target,(pid(old) as Int).takeIf { it > 0 },true)
                } else {
                    val result = route.start(target,app,hostingRecord,context.packageName) ?: throw CapabilityUnavailable("系统未接受进程启动请求")
                    receipt(pkg,target,(pid(result) as Int).takeIf { it > 0 },false)
                }
            }
        }
        private fun receipt(pkg:String,process:String,pid:Int?,reused:Boolean) = mapOf("status" to "ACCEPTED","packageName" to pkg,"userId" to user,"processName" to process,"pid" to pid,"reused" to reused)
    }
    private inner class Activities(private val atms: Any) : Reader {
        private val lock by lazy { field(atms.javaClass,"mGlobalLock").get(atms) ?: error("窗口锁缺失") }
        private val rootField by lazy { optionalField(atms.javaClass,"mRootWindowContainer") ?: field(atms.javaClass,"mRootActivityContainer") }
        private val legacy by lazy { rootField.name == "mRootActivityContainer" }
        private val record by lazy { access.type("com.android.server.wm.ActivityRecord") }
        private val info by lazy { field(record,"info",ActivityInfo::class.java) }
        private val visible by lazy { if(legacy) getter(record,"isVisible","visible",Boolean::class.javaPrimitiveType!!) else getter(record,"isVisible","mVisible",Boolean::class.javaPrimitiveType!!) }
        private val display by lazy { method(record,"getDisplayId",Int::class.javaPrimitiveType!!) }
        private val traverse by lazy { if(legacy)null else method(rootField.type,"forAllActivities",Void.TYPE,Consumer::class.java) }
        private val children by lazy { if(legacy) listOf("RootActivityContainer" to "mActivityDisplays","ActivityDisplay" to "mStacks","ActivityStack" to "mTaskHistory","TaskRecord" to "mActivities")
            .associate { (owner,key) -> key to field(access.type("com.android.server.wm.$owner"),key) } else emptyMap() }
        private val launchRoute: Pair<Boolean,Method> by lazy {
            val caller = access.type("android.app.IApplicationThread")
            val profiler = access.type("android.app.ProfilerInfo")
            val rest = arrayOf(Intent::class.java,String::class.java,IBinder::class.java,String::class.java,Int::class.javaPrimitiveType!!,Int::class.javaPrimitiveType!!,profiler,Bundle::class.java,Int::class.javaPrimitiveType!!)
            val current = optionalMethod(atms.javaClass,"startActivityAsUser",Int::class.javaPrimitiveType!!,caller,String::class.java,String::class.java,*rest)
            (current != null) to (current ?: method(atms.javaClass,"startActivityAsUser",Int::class.javaPrimitiveType!!,caller,String::class.java,*rest))
        }
        override fun snapshot(token: RunToken): ApplicationVisibilitySnapshot {
            val monitor=lock;val rootAccess=rootField;val isLegacy=legacy
            val visibleAccess=visible;val displayAccess=display;val traversal=traverse;val childAccess=children;val infoAccess=info
            val budget=ApplicationSnapshotBudget()
            val rows = synchronized(monitor) {
            val root = rootAccess.get(atms) ?: error("Activity 容器尚未就绪")
            var visited = 0
            fun row(value: Any): ApplicationVisibility? {
                token.check();require(++visited <= 8192) { "Activity 数量超过预算" }
                if(!(visibleAccess(value) as Boolean))return null
                val app = infoAccess.get(value) as ActivityInfo
                budget.visibility(app.packageName)
                return ApplicationVisibility(app.packageName,app.applicationInfo.uid/100000,displayAccess.invoke(value) as Int)
            }
            if(isLegacy) ApplicationSourceSnapshots.legacyActivities(root,{ value,key -> childAccess.getValue(key).get(value) },::row)
                else ArrayList<ApplicationVisibility>().also { result -> traversal!!.invoke(root,Consumer<Any> { row(it)?.let(result::add) }) }
            }
            return ApplicationVisibilitySnapshot(rows)
        }
        override fun execute(plan: SystemControlPlan, token: RunToken): Any {
            val targets = ApplicationCapabilities.packages(plan)
            require(targets.isNotEmpty()) { "请选择要启动的应用" }
            val (feature, launch) = launchRoute
            fun launchOne(pkg: String): Map<String, Any?> {
                val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: throw CapabilityUnavailable("应用没有桌面启动入口")
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                token.check()
                val args = mutableListOf<Any?>(null, context.packageName)
                if (feature) args.add(null)
                args.addAll(listOf(intent, intent.resolveTypeIfNeeded(context.contentResolver), null, null, 0, 0, null, null, user))
                val result = invoke(launch, atms, *args.toTypedArray()) as Int
                check(result in 0..99) { "系统未接受应用启动请求：$result" }
                return mapOf("status" to "ACCEPTED", "packageName" to pkg, "userId" to user, "component" to intent.component?.flattenToString(), "startResult" to result)
            }
            if (targets.size == 1) return launchOne(targets.single())
            val items = targets.map { pkg ->
                token.check()
                runCatching { launchOne(pkg) }.getOrElse { failure ->
                    if (failure is java.util.concurrent.CancellationException ||
                        failure is DeadlineExceeded ||
                        failure is Error
                    ) throw failure
                    mapOf("status" to "FAILED", "packageName" to pkg, "userId" to user, "error" to (failure.message ?: failure.javaClass.simpleName))
                }
            }
            val succeeded = items.count { it["status"] == "ACCEPTED" }
            val status = when {
                succeeded == items.size -> "ACCEPTED"
                succeeded > 0 -> "PARTIAL"
                else -> "FAILED"
            }
            return mapOf("status" to status, "userId" to user, "count" to items.size, "items" to items)
        }
    }
    companion object {
        private fun field(owner:Class<*>,name:String,type:Class<*>?=null):Field = optionalField(owner,name,type) ?: throw NoSuchFieldException("${owner.name}.$name")
        private fun optionalField(owner:Class<*>,name:String,type:Class<*>?=null):Field? {
            var current:Class<*>?=owner
            while(current!=null) {
                try { return current.getDeclaredField(name).apply { require(type==null || this.type==type);isAccessible=true } }
                catch(_:NoSuchFieldException) { current=current.superclass }
            }
            return null
        }
        private fun method(owner:Class<*>,name:String,result:Class<*>?,vararg args:Class<*>):Method = optionalMethod(owner,name,result,*args) ?: throw NoSuchMethodException("${owner.name}.$name")
        private fun optionalMethod(owner:Class<*>,name:String,result:Class<*>?,vararg args:Class<*>):Method? {
            var current:Class<*>?=owner
            while(current!=null) {
                try { return current.getDeclaredMethod(name,*args).apply { require(result==null || returnType==result);isAccessible=true } }
                catch(_:NoSuchMethodException) { current=current.superclass }
            }
            return null
        }
        private fun getter(owner:Class<*>,name:String,old:String,result:Class<*>):(Any)->Any? {
            val method=optionalMethod(owner,name,result)
            if(method!=null)return { method.invoke(it) }
            val field=field(owner,old,result);return {field.get(it)}
        }
        private fun unwrap(t:Throwable):Throwable=if(t is InvocationTargetException)t.targetException else t
        private fun invoke(method:Method,receiver:Any,vararg args:Any?):Any? = try { method.invoke(receiver,*args) } catch(t:InvocationTargetException) { throw t.targetException }
    }
}
