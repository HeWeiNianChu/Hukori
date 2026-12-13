package com.hewei.hukori.hook

import android.os.Handler
import com.hewei.hukori.model.SystemBar
import java.util.concurrent.CompletableFuture

/** AOSP 15/16's in-process InsetsController also drives the hidden control target. The wrapper
 * keeps the verified InsetsControlTarget interface and delegates geometry/animation to Android.
 * Android owns borrowed surfaces. Only the handles copied for this controller are retired here. */
internal class SystemBarNativeTarget(private val m: SystemBarMembers) {
    private val policy = SystemBarWindowBindings.IP
    private val target = m.optionalType("$policy\$ControlTarget")
    private val controller = target?.let { m.optionalField(it.name, "mInsetsController", "android.view.InsetsController") }
    private val ctor = if (controller != null) target?.declaredConstructors?.singleOrNull {
        it.parameterTypes.map(SystemSourceMethods::typeName) == listOf(SystemBarWindowBindings.DC, "java.lang.String")
    }?.apply { isAccessible = true } else null
    val available get() = ctor != null
    private val owner = "android.view.InsetsController"
    private val running = if (controller != null) m.field(owner, "mRunningAnimations", "java.util.ArrayList") else null
    private val runner = running?.let {
        m.optionalField("$owner\$RunningAnimation", "mRunner", "android.view.InsetsAnimationControlRunner")
            ?: m.field("$owner\$RunningAnimation", "runner", "android.view.InsetsAnimationControlRunner")
    }
    private val runnerTypes = running?.let { m.method("android.view.InsetsAnimationControlRunner", "getTypes", "int") }
    private val requested = controller?.let { m.method(owner, "getRequestedVisibleTypes", "int") }
    private val stateChanged = if (available) m.method(owner, "onStateChanged", "boolean", "android.view.InsetsState") else null
    private val controlsChanged = if (available) m.method(owner, "onControlsChanged", "void", "android.view.InsetsSourceControl[]") else null
    private val hide = if (available) m.method(owner, "hide", "void", "int") else null
    private val cancel = if (available) m.method(owner, "cancelExistingAnimations", "void") else null
    private val copyControl = if (available) m.type("android.view.InsetsSourceControl").getDeclaredConstructor(m.type("android.view.InsetsSourceControl")) else null
    private val releaseControl = if (available) m.method("android.view.InsetsSourceControl", "release", "void", "java.util.function.Consumer") else null
    private val releaseSurface = if (available) m.method("android.view.SurfaceControl", "release", "void") else null
    private val copyState = if (available) m.type("android.view.InsetsState").getDeclaredConstructor(m.type("android.view.InsetsState"), Boolean::class.javaPrimitiveType) else null
    private val controls = controller?.let { m.field(owner, "mSourceConsumers", "android.util.SparseArray") }
    private val pending = if (available) m.field(owner, "mTmpControlArray", "android.util.SparseArray") else null
    private val mainHandler = if (available) m.field(owner, "mHandler", "android.os.Handler") else null
    private val getControl = controls?.let { m.method("android.view.InsetsSourceConsumer", "getControl", "android.view.InsetsSourceControl") }
    private val getLeash = controls?.let { m.method("android.view.InsetsSourceControl", "getLeash", "android.view.SurfaceControl") }
    private val type = controls?.let { m.method("android.view.InsetsSourceControl", "getType", "int") }
    private val valid = if (available) m.method("android.view.SurfaceControl", "isValid", "boolean") else null
    private val animationHandler = if (available) m.field("android.view.InsetsAnimationThread", "sHandler", "android.os.Handler") else null
    init {
        if (controller != null) {
            m.hook("nativeFinished", m.method(owner, "notifyFinished", "void", "android.view.InsetsAnimationControlRunner", "boolean"))
        }
    }
    class Instance(val native: Any, val controller: Any) {
        var closing = false
        var retirement: CompletableFuture<Unit>? = null
        // Retain our copies until Android has released them. setControl can throw after assigning
        // the new control but before releasing the previous one; both must remain recoverable.
        val copies = ArrayList<Any>()
        var transferFailed = false
    }
    fun create(dc: Any): Instance {
        val value = requireNotNull(ctor).newInstance(dc, "HukoriHiddenBars")
        val engine = requireNotNull(controller!!.get(value))
        return Instance(value, engine)
    }
    fun controls(value: Instance, raw: Any, inputs: List<Any>) {
        check(!value.closing && !value.transferFailed) { "系统栏原生控制仍有未完成交接" }
        check(inputs.size <= 256) { "系统栏控制来源超过上限" }
        try {
            discardReleased(value)
            check(value.copies.size <= 256) { "系统栏旧控制尚未释放" }
            val state = copyState!!.newInstance(raw, true)
            stateChanged!!.invoke(value.controller, state)
            hide!!.invoke(value.controller, 3)
            val array = java.lang.reflect.Array.newInstance(m.type("android.view.InsetsSourceControl"), inputs.size)
            inputs.forEachIndexed { index, control ->
                val copy = copyControl!!.newInstance(control)
                value.copies += copy
                java.lang.reflect.Array.set(array, index, copy)
            }
            controlsChanged!!.invoke(value.controller, array)
            discardReleased(value)
        } catch (failure: Throwable) {
            value.transferFailed = true
            throw failure
        }
    }
    private fun discardReleased(value: Instance) {
        value.copies.removeAll { copy -> getLeash!!.invoke(copy)?.let { valid!!.invoke(it) != true } != false }
    }
    /** Main/WMS thread only. A stable owned controller can establish a cold baseline; its
     * optimistic local InsetsState cannot establish a frame while an animation is in flight. */
    fun stable(target: Any?, bar: SystemBar, sameLeash: (Any) -> Boolean): Boolean? {
        if (target == null || controller?.declaringClass?.isInstance(target) != true) return null
        return stableController(requireNotNull(controller.get(target)), bar, sameLeash)
    }
    fun stableController(engine: Any, bar: SystemBar, sameLeash: (Any) -> Boolean): Boolean? {
        val bit = if (bar == SystemBar.STATUS) 1 else 2
        val active = running!!.get(engine) as List<*>
        check(active.size <= 32)
        if (active.any { entry -> entry != null && (runnerTypes!!.invoke(runner!!.get(entry)) as Int) and bit != 0 }) return null
        val consumers = controls!!.get(engine) as android.util.SparseArray<*>
        check(consumers.size() <= 256)
        val matched = (0 until consumers.size()).any { i ->
            val control = getControl!!.invoke(consumers.valueAt(i))
            control != null && type!!.invoke(control) == bit && getLeash!!.invoke(control)?.let(sameLeash) == true
        }
        return if (matched) (requested!!.invoke(engine) as Int) and bit != 0 else null
    }
    fun close(value: Instance): CompletableFuture<Unit> {
        value.retirement?.takeIf { !it.isCompletedExceptionally }?.let { return it }
        value.closing = true
        val result = CompletableFuture<Unit>().also { value.retirement = it }
        try {
            // A failed onControlsChanged may leave its temporary map populated. It belongs only
            // to this owned controller; clearing it prevents revoke from re-adopting those copies.
            (pending!!.get(value.controller) as android.util.SparseArray<*>).clear()
            cancel!!.invoke(value.controller)
            controlsChanged!!.invoke(value.controller, null as Any?)
            check((running!!.get(value.controller) as List<*>).isEmpty()) { "系统栏原生动画仍持有控制" }
            val consumers = controls!!.get(value.controller) as android.util.SparseArray<*>
            check(consumers.size() <= 256 && (0 until consumers.size()).all { getControl!!.invoke(consumers.valueAt(it)) == null }) {
                "系统栏原生控制尚未撤销"
            }
            // Android's consumer release is idempotent (isValid guard). Orphaned copies from a
            // partial transfer are ours too; no borrowed control or SurfaceControl is released.
            value.copies.toList().forEach { copy ->
                releaseControl!!.invoke(copy, java.util.function.Consumer<Any> { releaseSurface!!.invoke(it) })
                value.copies.remove(copy)
            }
            val main = mainHandler!!.get(value.controller) as Handler
            val finish = Runnable {
                try { check(main.post { result.complete(Unit) }) { "系统栏原生主线程收尾未提交" } }
                catch (failure: Throwable) { result.completeExceptionally(failure) }
            }
            // Cancel posts to InsetsAnimationThread; its completion can post back to main.
            // Witness both queues in order, without owning or stopping either system thread.
            val handler = synchronized(animationHandler!!.declaringClass) { animationHandler.get(null) as? Handler }
            if (handler == null) finish.run()
            else check(handler.post(finish)) { "系统栏原生动画线程收尾未提交" }
        } catch (failure: Throwable) { result.completeExceptionally(failure) }
        return result
    }
}
