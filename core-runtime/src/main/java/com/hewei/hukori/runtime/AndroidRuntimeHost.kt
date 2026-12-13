package com.hewei.hukori.runtime

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.*
import android.provider.Settings
import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import java.io.File
import java.util.concurrent.TimeUnit

class AndroidRuntimeHost(
    override val context: Context,
    private val read: () -> RuleSnapshot,
    private val write: ((RuleSnapshot) -> RuleSnapshot) -> Unit,
    private val proxyShell: (ScriptNode, RunToken) -> ShellResult,
    override val data: RuntimeData? = null,
    private val currentUser: () -> Int = { 0 },
    private val reloadable: Boolean = false,
    override val screenContent: ScreenContentEngine? = null,
) : RuntimeHost, AutoCloseable {
    @Volatile override var conditionObservations: ConditionObservationPort? = null
    @Volatile override var waitClock: WaitClock? = null
    @Volatile var imageAssets: ((Set<String>) -> AutoCloseable)? = null
    override fun retainImageAssets(ids: Set<String>): AutoCloseable = if(ids.isEmpty())AutoCloseable{} else requireNotNull(imageAssets) { "原图资源服务不可用" }(ids)
    override val process = java.io.File("/proc/self/cmdline").readText().substringBefore('\u0000')
    override val uid = Process.myUid()
    private val fileOwner=lazy { if(process=="system_server")HukoriFileWorkers.create { read().runtime.customSu } else null }
    override fun files()=fileOwner.value
    private val dispatchers = AndroidScriptDispatchers(reloadable)
    private val services by lazy {
        mapOf("activity" to ActivityHandle(context), "ui" to UiHandle(context), "data" to DataHandle(context),
            "input" to InputHandle(context), "hw" to HardwareHandle(context), "battery" to BatteryHandle(context))
    }
    override fun executionScope():Long=currentUser().toLong()
    override fun snapshot() = read()
    override fun update(change: (RuleSnapshot) -> RuleSnapshot) = write(change)
    override fun workingDirectory(): String {
        val dir = File("/data/system/hukori/users/${currentUser()}/scripts")
        check(dir.isDirectory || dir.mkdirs()) { "无法创建应弦脚本目录" }
        return dir.absolutePath
    }
    override fun handles(): Map<String, Any> = services
    override fun onThread(thread: ScriptThread, token: RunToken, block: () -> Any?): Any? {
        check(!context.packageManager.isSafeMode) { "系统安全模式下不能执行脚本" }
        return dispatchers.execute(thread, token, block)
    }

    override fun scriptDispatcher(thread: ScriptThread): CoroutineDispatcher = dispatchers.dispatcher(thread)
    override suspend fun onThreadSuspending(thread:ScriptThread,token:RunToken,block:()->Any?):Any? =
        dispatchers.executeSuspending(thread,token) {
            check(!context.packageManager.isSafeMode) { "系统安全模式下不能执行脚本" };block()
        }
    override suspend fun <T> scriptSequence(thread: ScriptThread, block: suspend () -> T): T =
        dispatchers.sequence(thread,block)
    override fun shell(node: ScriptNode, token: RunToken): ShellResult = when(node.shellChannel) {
        ShellChannel.APP_PROXY, ShellChannel.INJECTED -> proxyShell(node, token)
        ShellChannel.LEGACY_PROCESS -> ShellExecutor().execute(node.source, node.root, token)
    }
    override fun close() { if(fileOwner.isInitialized())fileOwner.value?.close();dispatchers.close() }
    fun awaitClosed(timeoutMs:Long):Boolean {
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        if(!dispatchers.awaitClosed(timeoutMs))return false
        return !fileOwner.isInitialized() || fileOwner.value?.awaitClosed(
            TimeUnit.NANOSECONDS.toMillis((deadline-System.nanoTime()).coerceAtLeast(0))) != false
    }
}
class ActivityHandle(private val context: Context) {
    fun getActivityManager() = context.getSystemService(android.app.ActivityManager::class.java)
    fun getPackageManager() = context.packageManager
    fun startActivity(intent: Intent) = context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    fun forceStopPackage(packageName: String) = getActivityManager().javaClass.getMethod("forceStopPackage", String::class.java).invoke(getActivityManager(), packageName)
}
class UiHandle(private val context: Context) {
    fun getContext() = context
    fun getWindowManager() = context.getSystemService(android.view.WindowManager::class.java)
    fun getMainHandler() = Handler(Looper.getMainLooper())
    fun toast(message: String) { Handler(Looper.getMainLooper()).post { android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show() } }
}
class DataHandle(private val context: Context) {
    fun isDataEnabled() = context.getSystemService(android.telephony.TelephonyManager::class.java).isDataEnabled
    fun setDataEnabled(enabled: Boolean) {
        val service = context.getSystemService(android.telephony.TelephonyManager::class.java)
        service.javaClass.getMethod("setDataEnabled", Boolean::class.javaPrimitiveType).invoke(service, enabled)
    }
    fun getContentResolver() = context.contentResolver
}
class InputHandle(private val context: Context) {
    fun getInputManager() = context.getSystemService(android.hardware.input.InputManager::class.java)
    fun injectInputEvent(event: android.view.InputEvent, mode: Int): Boolean {
        val manager = getInputManager()
        return manager.javaClass.getMethod("injectInputEvent", android.view.InputEvent::class.java, Int::class.javaPrimitiveType).invoke(manager, event, mode) as Boolean
    }
}
class HardwareHandle(private val context: Context) {
    fun getPowerManager() = context.getSystemService(PowerManager::class.java)
    fun isInteractive() = getPowerManager().isInteractive
    fun getWifiManager() = context.getSystemService(android.net.wifi.WifiManager::class.java)
    fun getBluetoothAdapter() = context.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
}
class BatteryHandle(private val context: Context) {
    fun getBatteryManager() = context.getSystemService(BatteryManager::class.java)
    fun getLevel() = getBatteryManager().getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    fun isCharging() = getBatteryManager().isCharging
    fun getBatteryInfo(): Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
}

/** Both product and owned-process validation exercise these same dispatcher choices. */
class AndroidScriptDispatchers(private val reloadable:Boolean=false) : AutoCloseable {
    private val uiThread = HandlerThread("HukoriJS").apply { start() }
    private val ui = Handler(uiThread.looper).asCoroutineDispatcher("HukoriJS")
    private val ownedThreads=java.util.concurrent.CopyOnWriteArrayList<Thread>()
    private fun worker(runnable:Runnable,name:String)=Thread(runnable,name).apply {
        isDaemon=true
        // Prune only threads already proven terminated; retain the current worker until
        // Thread.run has exited so awaitClosed still joins actual worker lifetimes.
        ownedThreads.removeAll { !it.isAlive && it.state==Thread.State.TERMINATED }
        ownedThreads.add(this)
    }
    private val ownedDefault = if(reloadable) java.util.concurrent.ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,java.util.concurrent.ArrayBlockingQueue(128),{ r -> worker(r,"hukori-script-default") }).apply { allowCoreThreadTimeOut(true) } else null
    private val ownedIo = if(reloadable) java.util.concurrent.ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,java.util.concurrent.ArrayBlockingQueue(128),{ r -> worker(r,"hukori-script-io") }).apply { allowCoreThreadTimeOut(true) } else null
    private val defaultDispatcher=ownedDefault?.asCoroutineDispatcher() ?: Dispatchers.Default
    private val ioDispatcher=ownedIo?.asCoroutineDispatcher() ?: Dispatchers.IO
    fun dispatcher(thread: ScriptThread): CoroutineDispatcher = when(thread) {
        ScriptThread.Default -> defaultDispatcher; ScriptThread.IO -> ioDispatcher; ScriptThread.UI -> ui
    }
    fun execute(thread: ScriptThread, token: RunToken, block: () -> Any?): Any? =
        onScriptDispatcher(dispatcher(thread), token, block)
    suspend fun <T> sequence(thread: ScriptThread, block: suspend () -> T): T {
        val dispatcher=dispatcher(thread)
        return withContext(dispatcher) { block() }
    }
    suspend fun executeSuspending(thread:ScriptThread,token:RunToken,block:()->Any?):Any? {
        val dispatcher=dispatcher(thread)
        return onScriptDispatcherSuspending(dispatcher,token,block)
    }
    override fun close() { uiThread.quitSafely();ownedDefault?.shutdownNow();ownedIo?.shutdownNow() }
    fun awaitClosed(timeoutMs:Long):Boolean {
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        if(Thread.currentThread()===uiThread||Thread.currentThread() in ownedThreads)return false
        if(!listOfNotNull(ownedDefault,ownedIo).all { it.awaitTermination((deadline-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS) })return false
        // Executor termination can be signalled before its final worker Thread.run exits.
        // Join actual threads before declaring the old module generation safe to retire.
        return (ownedThreads.toList()+uiThread).all { thread ->
            if(thread.isAlive)TimeUnit.NANOSECONDS.timedJoin(thread,(deadline-System.nanoTime()).coerceAtLeast(0))
            !thread.isAlive
        }
    }
}
