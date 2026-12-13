package com.hewei.hukori.hook

import android.os.Handler
import android.os.Looper
import com.hewei.hukori.runtime.CapabilityUnavailable

/** Exact AOSP 8/10/16 layouts; selected by real members, never an SDK/ROM whitelist. */
internal class QuickSettingsLegacyTileAccess(members: SystemBarMembers) {
    private val name = "com.android.systemui.qs.tileimpl.QSTileImpl"
    private val type = members.type(name)
    private val worker = members.field(name, "mHandler")
    private val ui = members.field(name, "mUiHandler")
    private val internalListener = members.optional(name, "handleSetListeningInternal", "void", "java.lang.Object", "boolean")
    private val nestListener = if (internalListener == null)
        members.optional(name, "-\$\$Nest\$mhandleSetListeningInternal", "void", name, "java.lang.Object", "boolean") else null
    private val listener = internalListener ?: nestListener ?: members.method(name, "setListening", "void", "java.lang.Object", "boolean")
    private val refresh = members.method(name, "handleRefreshState", "void", "java.lang.Object")
    private val listeners = members.field(name, "mListeners")
    init {
        require(Handler::class.java.isAssignableFrom(worker.type) && Handler::class.java.isAssignableFrom(ui.type)) {
            "磁贴工作队列类型未匹配"
        }
        require(java.lang.reflect.Modifier.isStatic(listener.modifiers) == (nestListener != null)) { "磁贴监听调用形式未匹配" }
        require(Set::class.java.isAssignableFrom(listeners.type)) { "磁贴监听归属类型未匹配" }
    }
    private fun setListening(tile: Any, token: Any, value: Boolean) {
        if (nestListener != null) listener.invoke(null, tile, token, value)
        else listener.invoke(tile, token, value)
    }
    fun matches(tile: Any): Boolean = type.isInstance(tile)
    fun <T> plan(tile: Any, validate: () -> Unit, submitOnUi: (() -> Unit)? = null,
        perform: () -> T): QuickSettingsTileWork.Plan<T> {
        val handler = worker.get(tile) as? Handler ?: throw CapabilityUnavailable("磁贴工作队列未就绪")
        val uiHandler = ui.get(tile) as? Handler ?: throw CapabilityUnavailable("磁贴界面队列未就绪")
        check(handler.looper !== Looper.myLooper()) { "磁贴工作线程不能等待自身" }
        val workQueue = QuickSettingsTileWork.Queue { handler.post(it) }
        val uiQueue = QuickSettingsTileWork.Queue { uiHandler.post(it) }
        var releaseFailure: Throwable? = null
        return QuickSettingsTileWork.Plan(workQueue, uiQueue, if (internalListener == null && nestListener == null) uiQueue else workQueue,
            acquire = { token ->
                validate()
                setListening(tile, token, true)
                check((listeners.get(tile) as Set<*>).contains(token)) { "磁贴监听未建立" }
            },
            release = { token ->
                // Original remove(token) precedes the subclass/lifecycle cleanup. A failed removal
                // with an absent token cannot be repaired by repeating a now-no-op false call.
                releaseFailure?.let { previous ->
                    if (!(listeners.get(tile) as Set<*>).contains(token)) throw previous
                }
                try {
                    setListening(tile, token, false)
                    check(!(listeners.get(tile) as Set<*>).contains(token)) { "磁贴监听尚未退出" }
                    releaseFailure = null
                } catch (error: Throwable) { releaseFailure = error; throw error }
            },
            perform = {
                check(Looper.myLooper() === handler.looper) { "磁贴工作线程不匹配" }
                validate()
                // Direct original body preserves its exceptions; H.handleMessage otherwise logs and
                // swallows them, making a failed refresh indistinguishable from a stale cached value.
                refresh.invoke(tile, null)
                validate()
                perform()
            },
            submitOnUi = submitOnUi?.let { submit -> {
                check(Looper.myLooper() === uiHandler.looper) { "磁贴界面线程不匹配" }
                validate()
                submit()
            } })
    }
}
