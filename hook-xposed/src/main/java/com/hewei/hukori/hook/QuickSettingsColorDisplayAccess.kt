package com.hewei.hukori.hook

import android.os.Handler
import android.os.Looper
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException

/** One original-queue activation read, serialized with ColorDisplayService user setup/teardown. */
internal class QuickSettingsColorDisplayAccess(
    m: SystemBarMembers,
    private val service: () -> Any?,
    private val validateUser: (Int) -> Unit,
    private val retain: () -> AutoCloseable,
    private val capacity: Int = 16,
    private val queue: (Any) -> SystemBarTasks = { target ->
        val handler = target as Handler
        check(Looper.myLooper() !== handler.looper) { "不能在颜色显示线程等待自身" }
        SystemBarTasks(handler::post, handler::removeCallbacks, 1)
    },
) {
    init { require(capacity > 0) }
    private val serviceName = "com.android.server.display.color.ColorDisplayService"
    private val binderName = "$serviceName\$BinderService"
    private val binderType = m.type(binderName)
    private val owner = m.field(binderName, "this\$0", serviceName)
    private val handler = m.field(serviceName, "mHandler", "android.os.Handler")
    private val currentUser = m.field(serviceName, "mCurrentUser", "int")
    private val boot = m.field(serviceName, "mBootCompleted", "boolean")
    private val setup = m.field(serviceName, "mUserSetupObserver", "android.database.ContentObserver")
    private val night = m.field(serviceName, "mNightDisplayTintController", "$serviceName\$NightDisplayTintController")
    private val reduced = m.field(serviceName, "mReduceBrightColorsTintController", "com.android.server.display.color.ReduceBrightColorsTintController")
    private val tint = "com.android.server.display.color.TintController"
    private val unset = m.method(tint, "isActivatedStateNotSet", "boolean")
    private val activated = m.method(tint, "isActivated", "boolean")
    private val active = HashSet<SystemBarTasks>()
    private val lock = Any()
    val idle: Boolean get() = synchronized(lock) { active.isEmpty() }

    fun read(user: Int, reduceBrightColors: Boolean, timeoutMs: Long = 2000): Boolean {
        require(user >= 0 && timeoutMs >= 0)
        val lease = retain()
        var transferred = false
        try {
            validateUser(user)
            val selected = service()
            if (!binderType.isInstance(selected)) throw CapabilityUnavailable("颜色显示本地服务契约未匹配")
            val original = owner.get(selected) ?: throw CapabilityUnavailable("颜色显示服务尚未就绪")
            val originalHandler = handler.get(original) ?: throw CapabilityUnavailable("颜色显示队列尚未就绪")
            val field = if (reduceBrightColors) reduced else night
            val controller = field.get(original) ?: throw CapabilityUnavailable("颜色显示控制器尚未就绪")
            val tasks = queue(originalHandler)
            synchronized(lock) {
                if (active.size >= capacity) throw RejectedExecutionException("颜色显示读取队列已满")
                active += tasks
            }
            tasks.whenClosed {
                synchronized(lock) { active.remove(tasks) }
                lease.close()
            }
            transferred = true
            return tasks.use {
                val result = tasks.submit {
                    // No service lookup, Binder, setting read or external validation in this queue.
                    if (owner.get(selected) !== original || handler.get(original) !== originalHandler ||
                        field.get(original) !== controller || currentUser.getInt(original) != user ||
                        !boot.getBoolean(original) || setup.get(original) != null || unset.call(controller) != false)
                        throw CapabilityUnavailable("颜色显示用户或初始化状态尚未就绪")
                    activated.call(controller) as Boolean
                }
                val value = try { result.future.get(timeoutMs, TimeUnit.MILLISECONDS) }
                catch (failure: ExecutionException) { throw (failure.cause ?: failure) }
                catch (failure: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
                validateUser(user)
                if (service() !== selected || owner.get(selected) !== original ||
                    handler.get(original) !== originalHandler || field.get(original) !== controller)
                    throw CapabilityUnavailable("颜色显示来源在读取期间变化")
                value
            }
        } finally { if (!transferred) lease.close() }
    }
}

private fun Method.call(receiver: Any?): Any? = try { invoke(receiver) }
catch (failure: InvocationTargetException) { throw failure.targetException }
