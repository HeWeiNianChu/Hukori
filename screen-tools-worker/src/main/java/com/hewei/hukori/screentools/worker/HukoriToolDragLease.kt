package com.hewei.hukori.screentools.worker

import android.content.ClipData
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.view.Surface
import android.view.View
import com.hewei.hukori.ipc.DialogCaller
import com.hewei.hukori.ipc.IHukoriScreenToolDrag
import com.hewei.hukori.model.ScreenToolWorkerProtocol
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method
import java.lang.reflect.InvocationTargetException

/** AOSP 8 Session.cancelDragAndDrop reports absence/mismatch before any cancellation. */
internal fun hukoriLegacyDragTokenAbsent(error: Throwable): Boolean {
    val cause = (error as? InvocationTargetException)?.targetException ?: return false
    return cause is IllegalStateException && cause.message in setOf(
        "cancelDragAndDrop() without prepareDrag()",
        "cancelDragAndDrop() does not match prepareDrag()",
    )
}

/**
 * Only this application process submits the drag: Android 8/9 use Binder's caller
 * UID, later releases use Session.mUid. No shared View/AttachInfo/session is changed.
 * The source window remains owned by its original system host until its end event.
 */
internal class HukoriToolDragLease(
    private val uid: Int,
    private val authority: String,
    private val report: (Throwable) -> Unit,
    private val retired: () -> Unit,
) : IHukoriScreenToolDrag.Stub() {
    private val lock = Any()
    private var busy = false
    private var cancelled = false
    private var endSeen = false
    private var didRetire = false
    private var prepared = false
    private var submitted = false
    private var window: Any? = null
    private var session: Any? = null
    private var route: Method? = null
    private var cancelRoute: Method? = null
    private var token: IBinder? = null
    private var legacySurface: Surface? = null
    private var controlCopy: Any? = null
    private var prepareUncertain = false
    private var rejected = false
    private var cancelSent = false

    private fun caller() { DialogCaller.enforceUid(uid); check(Process.myUid() % 100000 >= 10000) }
    private fun method(type: Class<*>, name: String, vararg parameters: Class<*>): Method =
        (if (Build.VERSION.SDK_INT >= 28) HiddenApiBypass.getDeclaredMethod(type, name, *parameters)
        else type.getDeclaredMethod(name, *parameters)).apply { isAccessible = true }
    private fun optional(type: Class<*>, name: String, vararg parameters: Class<*>): Method? =
        try { method(type, name, *parameters) } catch (_: NoSuchMethodException) { null }
    private inline fun <T> call(block: () -> T): T {
        synchronized(lock) { check(!busy && !didRetire); busy = true }
        val identity = Binder.clearCallingIdentity()
        try { return block() }
        finally { Binder.restoreCallingIdentity(identity); synchronized(lock) { busy = false }; advance() }
    }
    override fun prepare(source: IBinder, flags: Int, width: Int, height: Int): Bundle {
        caller()
        require(uid == Process.SYSTEM_UID) { "应用窗口应使用公开拖放接口" }
        require(width in 1..8192 && height in 1..8192 && width.toLong() * height <= 16_777_216)
        require(flags == (View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ))
        return call {
            synchronized(lock) { check(!prepared && !cancelled); prepared = true }
            val windowClass = Class.forName("android.view.IWindow")
            val windowStub = Class.forName("android.view.IWindow\$Stub")
            val sessionClass = Class.forName("android.view.IWindowSession")
            val global = Class.forName("android.view.WindowManagerGlobal")
            check(windowClass.classLoader == String::class.java.classLoader && sessionClass.classLoader == windowClass.classLoader)
            val sourceWindow = method(windowStub, "asInterface", IBinder::class.java).invoke(null, source)
            val endpoint = method(global, "getWindowSession").invoke(null)
            val int = Int::class.javaPrimitiveType!!; val float = Float::class.javaPrimitiveType!!
            val legacy = optional(sessionClass, "prepareDrag", windowClass, int, int, int, Surface::class.java)
            val invoke: Method
            var deviceCoordinates = false
            val reply = Bundle()
            if (legacy != null) {
                invoke = method(sessionClass, "performDrag", windowClass, IBinder::class.java, int,
                    float, float, float, float, ClipData::class.java)
            } else {
                val controlClass = Class.forName("android.view.SurfaceControl")
                val modern = optional(sessionClass, "performDrag", windowClass, int, controlClass, int, int, int,
                    float, float, float, float, ClipData::class.java)
                invoke = modern ?: method(sessionClass, "performDrag", windowClass, int, controlClass, int,
                    float, float, float, float, ClipData::class.java)
                deviceCoordinates = modern != null
            }
            val cancel = optional(sessionClass, "cancelDragAndDrop", IBinder::class.java, Boolean::class.javaPrimitiveType!!)
                ?: method(sessionClass, "cancelDragAndDrop", IBinder::class.java)
            synchronized(lock) { window = sourceWindow; session = endpoint; route = invoke; cancelRoute = cancel }
            if (legacy != null) {
                val output = (if (Build.VERSION.SDK_INT >= 28) HiddenApiBypass.newInstance(Surface::class.java)
                    else Surface::class.java.getDeclaredConstructor().newInstance()) as Surface
                synchronized(lock) { legacySurface = output }
                synchronized(lock) { prepareUncertain = true }
                val preparedToken = legacy.invoke(endpoint, sourceWindow, flags, width, height, output) as IBinder?
                synchronized(lock) { token = preparedToken; prepareUncertain = false }
                check(preparedToken != null) { "系统拒绝准备拖放" }
                reply.putParcelable("surface", output)
            }
            reply.putBoolean("modern", legacy == null)
            reply.putBoolean("deviceCoordinates", deviceCoordinates)
            reply.putInt("flags", flags)
            reply
        }
    }
    override fun start(geometry: Bundle, clip: ClipData): Boolean {
        caller()
        return call {
            check(controlCopy == null) { "上次拖放数据副本尚未释放" }
            val surface = geometry.getParcelable<android.os.Parcelable>("control")
            require(surface == null || surface.javaClass.name == "android.view.SurfaceControl")
            controlCopy = surface
            var failure: Throwable? = null
            try {
                synchronized(lock) { check(prepared && !submitted && !cancelled) }
                require(clip.itemCount == 1)
                val item = clip.getItemAt(0)
                require(item.intent == null && (item.text?.length ?: 0) <= ScreenToolWorkerProtocol.MAX_TEXT_UNITS)
                item.uri?.let {
                    val ownedAuthority = "${Process.myUid() / 100000}@$authority"
                    require(it.scheme == "content" && it.authority == ownedAuthority &&
                        it.query == null && it.fragment == null && it.pathSegments.size == 2 &&
                        it.pathSegments[0] == "images") { "拖放图片来源不匹配" }
                    ScreenToolWorkerProtocol.validateId(it.pathSegments[1])
                }
                val coords = listOf("x", "y", "thumbX", "thumbY").map { geometry.getFloat(it).also { n -> require(n.isFinite() && kotlin.math.abs(n) <= 65536) } }
                val invoke = requireNotNull(route)
                val endpoint = requireNotNull(session)
                val source = requireNotNull(window)
                val touch = geometry.getInt("source")
                val accepted = if (legacySurface != null) {
                    synchronized(lock) { check(!cancelled); submitted = true }
                    invoke.invoke(endpoint, source, requireNotNull(token), touch, *coords.toTypedArray(), clip) as Boolean
                } else {
                    require(surface != null && surface.javaClass.name == "android.view.SurfaceControl")
                    val arguments = buildList<Any?>(invoke.parameterCount) {
                        add(source)
                        add(View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ)
                        add(surface)
                        add(touch)
                        if (invoke.parameterCount == 11) {
                            add(geometry.getInt("device"))
                            add(geometry.getInt("pointer"))
                        }
                        addAll(coords)
                        add(clip)
                    }.toTypedArray()
                    synchronized(lock) { check(!cancelled); submitted = true }
                    val result = invoke.invoke(endpoint, *arguments) as IBinder?
                    synchronized(lock) { token = result }
                    result != null
                }
                if (!accepted) synchronized(lock) {
                    rejected = true
                    // Android 8 has early false returns that leave its prepared token.
                    // Cancel it before retiring; modern null returns own no drag token.
                    if (legacySurface == null) endSeen = true else cancelled = true
                }
                accepted
            } catch (error: Throwable) { failure = error; throw error }
            finally {
                // This is the parcel's duplicate; WMS and the UI retain their own references.
                try { controlCopy?.let { method(it.javaClass, "release").invoke(it); controlCopy = null } }
                catch (error: Throwable) { if (failure == null) throw error else if (failure !== error) failure.addSuppressed(error) }
            }
        }
    }
    override fun cancel() {
        caller(); stop(false)?.let { throw it }
        synchronized(lock) {
            check(didRetire || (submitted && !rejected)) { "拖放准备或拒绝后的清理尚未确认，继续保留会话" }
        }
    }
    override fun ended() {
        caller()
        synchronized(lock) {
            // Before performDrag, there is no DRAG_ENDED event. A legacy prepared
            // token still needs a successful cancel before its owner can retire.
            if (submitted) endSeen = true
        }
        advance()?.let { throw it }
        synchronized(lock) { check(didRetire) { "拖放资源尚未退出" } }
    }
    fun stop(sourceDied: Boolean): Throwable? {
        synchronized(lock) { cancelled = true; if (sourceDied) endSeen = true }
        return advance()
    }
    private fun advance(): Throwable? {
        var failure: Throwable? = null
        val cancellation = synchronized(lock) {
            if (busy || didRetire) return null
            if (cancelled && !endSeen && !cancelSent && token != null) {
                busy = true
                Triple(requireNotNull(session), requireNotNull(cancelRoute), requireNotNull(token))
            } else null
        }
        if (cancellation != null) {
            val identity = Binder.clearCallingIdentity()
            try {
                val (endpoint, invoke, dragToken) = cancellation
                if (invoke.parameterCount == 2) invoke.invoke(endpoint, dragToken, false) else invoke.invoke(endpoint, dragToken)
                synchronized(lock) { cancelSent = true }
            } catch (error: Throwable) {
                val tokenGone = synchronized(lock) { legacySurface != null && (!submitted || rejected) } && hukoriLegacyDragTokenAbsent(error)
                if (tokenGone) synchronized(lock) { cancelSent = true }
                else { failure = error; report(error) }
            }
            finally { Binder.restoreCallingIdentity(identity); synchronized(lock) { busy = false } }
        }
        val release = synchronized(lock) {
            val ended = endSeen || (cancelled && (!submitted || rejected) && !prepareUncertain && (token == null || cancelSent))
            if (busy || !ended || didRetire) false else { busy = true; true }
        }
        if (release) {
            try {
                var cleanup: Throwable? = null
                try { controlCopy?.let { method(it.javaClass, "release").invoke(it); controlCopy = null } }
                catch (error: Throwable) { cleanup = error }
                try { legacySurface?.release(); legacySurface = null }
                catch (error: Throwable) { if (cleanup == null) cleanup = error else if (cleanup !== error) cleanup.addSuppressed(error) }
                cleanup?.let { throw it }
                window = null; session = null; route = null; cancelRoute = null; token = null
                synchronized(lock) { didRetire = true }
            } catch (error: Throwable) {
                failure?.let { if (it !== error) it.addSuppressed(error) } ?: run { failure = error }
                report(error)
            } finally { synchronized(lock) { busy = false } }
            if (synchronized(lock) { didRetire }) retired()
        }
        return failure
    }
}
