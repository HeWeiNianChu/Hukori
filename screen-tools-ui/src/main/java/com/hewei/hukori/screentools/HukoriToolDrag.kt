package com.hewei.hukori.screentools

import android.content.ClipData
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.PorterDuff
import android.os.Bundle
import android.os.Handler
import android.os.IInterface
import android.os.Looper
import android.os.Parcelable
import android.view.DragEvent
import android.view.Surface
import android.view.View
import com.hewei.hukori.ipc.IHukoriScreenToolDrag
import com.hewei.hukori.model.ScreenToolHost
import com.hewei.hukori.screentools.workerclient.HukoriToolWorkerClient
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor

/** One drag per session. Logical cancellation keeps the source alive until ACTION_DRAG_ENDED. */
internal class HukoriToolDrag(
    private val context: Context,
    private val host: ScreenToolHost,
    private val worker: HukoriToolWorkerClient,
    private val ui: Handler,
    private val io: Executor,
    private val changed: () -> Unit,
    private val report: (Throwable) -> Unit,
) : AutoCloseable {
    private var closed = false
    private var active: Active? = null
    private var calls = 0
    val isRetired: Boolean get() = closed && active == null && calls == 0
    private class Active(val source: View, val ended: (Boolean) -> Unit) {
        var remote: IHukoriScreenToolDrag? = null
        var surface: Surface? = null
        var control: Any? = null
        var surfaceSession: Any? = null
        var preparing = true
        var submitted = false
        var accepted: Boolean? = null
        var result: Boolean? = null
        var cancelled = false
        var cancelling = false
        var cancelSent = false
        var ending = false
    }
    private fun checkUi() = check(Looper.myLooper() === ui.looper)
    private fun field(owner: Any, name: String): Any = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)!!
    private fun method(owner: Any, name: String, vararg types: Class<*>) = owner.javaClass.getDeclaredMethod(name, *types).apply { isAccessible = true }

    /** The caller gives this owner exclusive use of source's OnDragListener for this drag. */
    suspend fun start(source: View, clip: ClipData, ended: (Boolean) -> Unit): Boolean = withContext(NonCancellable) {
        checkUi(); check(!closed && active == null && source.isAttachedToWindow)
        val value = Active(source, ended)
        active = value
        source.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENDED -> { value.result = event.result; settle(value); true }
                else -> false
            }
        }
        try {
            val flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
            val shadow = View.DragShadowBuilder(source)
            if (host == ScreenToolHost.APPLICATION) {
                check(android.os.Process.myUid() == context.applicationInfo.uid)
                value.submitted = true
                value.accepted = source.startDragAndDrop(clip, shadow, null, flags)
            } else {
                check(android.os.Process.myUid() == android.os.Process.SYSTEM_UID)
                val attach = View::class.java.getDeclaredField("mAttachInfo").apply { isAccessible = true }.get(source)!!
                val root = field(attach, "mViewRootImpl")
                val window = (field(attach, "mWindow") as IInterface).asBinder()
                // Do not replace mSession or the framework's mDragSurface/mDragToken.
                val size = Point(); val thumb = Point(); val touch = Point()
                shadow.onProvideShadowMetrics(size, thumb)
                require(size.x in 1..8192 && size.y in 1..8192 && size.x.toLong() * size.y <= 16_777_216)
                val endpoint = worker.openDrag().also { value.remote = it }
                if (closed || value.cancelled) return@withContext false
                val prepared = withContext(io.asCoroutineDispatcher()) { endpoint.prepare(window, flags, size.x, size.y) }
                if (prepared.getBoolean("modern")) makeSurface(value, root, size)
                else value.surface = requireNotNull(prepared.getParcelable<Surface>("surface"))
                val surface = requireNotNull(value.surface)
                val canvas = surface.lockCanvas(null)
                try { canvas.drawColor(0, PorterDuff.Mode.CLEAR); shadow.onDrawShadow(canvas) }
                finally { surface.unlockCanvasAndPost(canvas) }
                method(root, "getLastTouchPoint", Point::class.java).invoke(root, touch)
                val geometry = Bundle().apply {
                    putFloat("x", touch.x.toFloat()); putFloat("y", touch.y.toFloat())
                    putFloat("thumbX", thumb.x.toFloat()); putFloat("thumbY", thumb.y.toFloat())
                    putInt("source", method(root, "getLastTouchSource").invoke(root) as Int)
                    if (prepared.getBoolean("deviceCoordinates")) {
                        putInt("device", method(root, "getLastTouchDeviceId").invoke(root) as Int)
                        putInt("pointer", method(root, "getLastTouchPointerId").invoke(root) as Int)
                    }
                    value.control?.let { putParcelable("control", it as Parcelable) }
                }
                if (closed || value.cancelled) return@withContext false
                value.submitted = true
                value.accepted = withContext(io.asCoroutineDispatcher()) { endpoint.start(geometry, clip) }
            }
            value.accepted == true
        } catch (error: Throwable) {
            report(error)
            // An entered platform call with a lost reply is not proof of rejection.
            // Keep the listener and source; cancel this lease and await its end event.
            if (value.submitted && value.accepted == null) { value.cancelled = true; true } else false
        } finally {
            value.preparing = false
            if (closed || value.cancelled) cancelValue(value)
            settle(value)
        }
    }
    private fun makeSurface(value: Active, root: Any, size: Point) {
        val surfaceClass = Class.forName("android.view.SurfaceControl")
        val builderClass = Class.forName("android.view.SurfaceControl\$Builder")
        val parent = try { method(root, "getSurfaceControl").invoke(root) } catch (_: NoSuchMethodException) { null }
        val builder = if (parent != null) {
            builderClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance().also {
                method(it, "setParent", surfaceClass).invoke(it, parent)
            }
        } else {
            val sessionClass = Class.forName("android.view.SurfaceSession")
            val session = sessionClass.getDeclaredConstructor(Surface::class.java).apply { isAccessible = true }
                .newInstance(field(root, "mSurface")).also { value.surfaceSession = it }
            builderClass.getDeclaredConstructor(sessionClass).apply { isAccessible = true }.newInstance(session)
        }
        method(builder, "setName", String::class.java).invoke(builder, "Hukori drag")
        val int = Int::class.javaPrimitiveType!!
        val resize = try { method(builder, "setBufferSize", int, int) } catch (_: NoSuchMethodException) { method(builder, "setSize", int, int) }
        resize.invoke(builder, size.x, size.y)
        method(builder, "setFormat", int).invoke(builder, PixelFormat.TRANSLUCENT)
        val control = method(builder, "build").invoke(builder)!!.also { value.control = it }
        val surface = Surface::class.java.getDeclaredConstructor().apply { isAccessible = true }
            .newInstance().also { value.surface = it }
        Surface::class.java.getDeclaredMethod("copyFrom", surfaceClass).apply { isAccessible = true }.invoke(surface, control)
    }
    fun cancel() { checkUi(); active?.let { it.cancelled = true; cancelValue(it) } }
    private fun cancelValue(value: Active) {
        if (value.preparing || value.ending || value.cancelling || value.cancelSent || active !== value) return
        if (!value.submitted || value.accepted == false) { settle(value); return }
        if (host == ScreenToolHost.APPLICATION) {
            value.cancelling = true
            try { value.source.cancelDragAndDrop(); value.cancelSent = true }
            catch (error: Throwable) { report(error) }
            finally { value.cancelling = false; settle(value) }
        } else {
            value.cancelling = true
            dispatch({ requireNotNull(value.remote).cancel() }, { success ->
                value.cancelling = false; value.cancelSent = success; settle(value)
            })
        }
    }
    private fun dispatch(block: () -> Unit, complete: (Boolean) -> Unit) {
        calls++
        try { io.execute {
            var failure: Throwable? = null
            try { block() } catch (error: Throwable) { failure = error }
            if (!ui.post {
                calls--
                failure?.let(report)
                complete(failure == null)
                changed()
            }) report(IllegalStateException("拖放退出时 UI 线程不可用"))
        } } catch (error: Throwable) { calls--; report(error); complete(false); changed() }
    }
    private fun settle(value: Active) {
        checkUi()
        if (active !== value || value.preparing || value.ending || value.cancelling) return
        if (value.submitted && value.accepted != false && value.result == null) return
        value.ending = true
        dispatch({
            value.remote?.let {
                if (it.asBinder().isBinderAlive) {
                    // Only the real DragEvent may assert completion. A rejected or
                    // never-started legacy drag can still own a prepared WMS token.
                    if (value.result != null) it.ended() else it.cancel()
                }
                value.remote = null
            }
        }, { success ->
            if (!success) {
                // Retain the lease for an actual end event or an explicit close retry.
                value.ending = false
                return@dispatch
            }
            try {
                val cleanup = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
                cleanup.attempt { value.source.setOnDragListener(null) }
                cleanup.attempt { value.surface?.release(); value.surface = null }
                cleanup.attempt {
                    value.control?.let { control ->
                        // Android 9 only releases WMS's duplicate on early rejection.
                        // The creator must remove its still-owned layer as well.
                        if (!value.submitted || value.accepted == false) removeControl(control)
                        method(control, "release").invoke(control)
                        value.control = null
                    }
                }
                if (value.surface == null && value.control == null) cleanup.attempt {
                    value.surfaceSession?.let { method(it, "kill").invoke(it); value.surfaceSession = null }
                }
                cleanup.finish()
                active = null
            } catch (error: Throwable) { value.ending = false; report(error) }
            if (active !== value) try { value.ended(value.result == true && !value.cancelled) }
            catch (error: Throwable) { report(error) }
            changed()
        })
    }
    private fun removeControl(control: Any) {
        val transaction = try { Class.forName("android.view.SurfaceControl\$Transaction").getDeclaredConstructor().newInstance() }
        catch (_: ClassNotFoundException) { method(control, "destroy").invoke(control); return }
        try {
            val remove = try { method(transaction, "remove", control.javaClass) }
            catch (_: NoSuchMethodException) { method(control, "destroy").invoke(control); return }
            remove.invoke(transaction, control)
            method(transaction, "apply").invoke(transaction)
        } finally { (transaction as? AutoCloseable)?.close() }
    }
    override fun close() { checkUi(); closed = true; cancel(); active?.let(::settle); changed() }
}
