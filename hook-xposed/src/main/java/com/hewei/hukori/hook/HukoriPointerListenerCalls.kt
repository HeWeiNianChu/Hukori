package com.hewei.hukori.hook

import com.hewei.hukori.runtime.HukoriMethodContracts
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Preparation-only compatibility for the same WMS pointer dispatcher; never installs a Hook. */
internal class HukoriPointerListenerCalls(
    val listener: Class<*>,
    private val prepare: (Int) -> Registration,
) {
    class Registration(val add: (Any) -> Unit, val remove: (Any) -> Unit)
    fun forDisplay(display: Int): Registration = prepare(display)

    companion object {
        fun resolve(service: Any, owner: Class<*>, listener: Class<*>, type: (String) -> Class<*>): HukoriPointerListenerCalls? {
            require(owner.isInstance(service))
            for (perDisplay in listOf(true, false)) {
                val args = if (perDisplay) arrayOf(listener, Integer.TYPE) else arrayOf(listener)
                val add = HukoriMethodContracts.inherited(owner, "registerPointerEventListener", Void.TYPE, *args) ?: continue
                val remove = HukoriMethodContracts.inherited(owner, "unregisterPointerEventListener", Void.TYPE, *args) ?: continue
                return HukoriPointerListenerCalls(listener) { display ->
                    require(perDisplay || display == 0) { "此系统的指针监听接口只覆盖主屏" }
                    fun call(method: Method, value: Any) {
                        if (perDisplay) HukoriMethodContracts.invoke(method, service, value, display)
                        else HukoriMethodContracts.invoke(method, service, value)
                    }
                    Registration({ call(add, it) }, { call(remove, it) })
                }
            }
            // Android 15/17 samples remove the WMS wrapper, retaining DisplayContent's exact pair.
            val rootType: Class<*>
            val displayType: Class<*>
            val dispatcherType: Class<*>
            val lockType: Class<*>
            try {
                rootType = type("com.android.server.wm.RootWindowContainer")
                displayType = type("com.android.server.wm.DisplayContent")
                dispatcherType = type("com.android.server.wm.PointerEventDispatcher")
                lockType = type("com.android.server.wm.WindowManagerGlobalLock")
            } catch (_: ClassNotFoundException) { return null }
            val rootField = field(owner, "mRoot", rootType) ?: return null
            val lockField = field(owner, "mGlobalLock", lockType) ?: return null
            val dispatcherField = field(displayType, "mPointerEventDispatcher", dispatcherType) ?: return null
            val listenersField = field(dispatcherType, "mListeners", java.util.ArrayList::class.java) ?: return null
            // The captured dispatcher/list must remain the same objects for the listener lifetime.
            if (!Modifier.isFinal(dispatcherField.modifiers) || !Modifier.isFinal(listenersField.modifiers)) return null
            val lookup = HukoriMethodContracts.inherited(rootType, "getDisplayContent", displayType, Integer.TYPE) ?: return null
            val add = HukoriMethodContracts.inherited(displayType, "registerPointerEventListener", Void.TYPE, listener) ?: return null
            val remove = HukoriMethodContracts.inherited(displayType, "unregisterPointerEventListener", Void.TYPE, listener) ?: return null
            val boost = static(owner, "boostPriorityForLockedSection") ?: return null
            val reset = static(owner, "resetPriorityAfterLockedSection") ?: return null
            val lock = lockField.get(service) ?: error("窗口服务锁尚未就绪")
            val root = rootField.get(service) ?: error("显示屏根容器尚未就绪")
            fun <T> guarded(block: () -> T): T = synchronized(lock) {
                HukoriMethodContracts.invoke(boost, null)
                var failure: Throwable? = null
                try { block() }
                catch (error: Throwable) { failure = error; throw error }
                finally {
                    try { HukoriMethodContracts.invoke(reset, null) }
                    catch (error: Throwable) { if (failure == null) throw error else failure.addSuppressed(error) }
                }
            }
            return HukoriPointerListenerCalls(listener) { display ->
                val (target, listeners) = guarded {
                    val target = HukoriMethodContracts.invoke(lookup, root, display) ?: error("目标显示屏不存在")
                    val dispatcher = dispatcherField.get(target) ?: error("指针分发器尚未就绪")
                    val listeners = listenersField.get(dispatcher) as? java.util.ArrayList<*> ?: error("指针监听列表不可用")
                    target to listeners
                }
                Registration(add = { value -> guarded {
                    check(HukoriMethodContracts.invoke(lookup, root, display) === target) { "目标显示屏已替换" }
                    HukoriMethodContracts.invoke(add, target, value)
                    Unit
                } }, remove = { value -> guarded {
                    // dispose() clears this exact list. Absence is terminal evidence, not a timeout.
                    // Hold the same monitor used by register/unregister/dispose; never touch a replacement screen.
                    synchronized(listeners) {
                        if (listeners.any { it === value }) HukoriMethodContracts.invoke(remove, target, value)
                    }
                    Unit
                } })
            }
        }
        private fun field(owner: Class<*>, name: String, expected: Class<*>): Field? {
            var current: Class<*>? = owner
            while (current != null) {
                try {
                    return current.getDeclaredField(name).takeIf { it.type == expected && !Modifier.isStatic(it.modifiers) }
                        ?.apply { isAccessible = true }
                } catch (_: NoSuchFieldException) { current = current.superclass }
            }
            return null
        }
        private fun static(owner: Class<*>, name: String): Method? {
            var current: Class<*>? = owner
            while (current != null) {
                try {
                    return current.getDeclaredMethod(name).takeIf { it.returnType == Void.TYPE && Modifier.isStatic(it.modifiers) }
                        ?.apply { isAccessible = true }
                } catch (_: NoSuchMethodException) { current = current.superclass }
            }
            return null
        }
    }
}
