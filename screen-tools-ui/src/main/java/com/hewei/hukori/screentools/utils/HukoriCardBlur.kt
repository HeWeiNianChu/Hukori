package com.hewei.hukori.screentools.utils

import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import com.google.android.material.card.MaterialCardView
import com.hewei.hukori.screentools.lifecycle.HukoriCleanup
import java.lang.reflect.Method
import java.util.IdentityHashMap
import kotlin.math.roundToInt

/** GestureEVO's region blur, with a component owner instead of global hosts or a main-thread job. */
internal class HukoriCardBlur : AutoCloseable {
    private data class Contract(val root: Method, val create: Method, val radius: Method,
                                val corners: Method, val color: Method)
    private val contract = runCatching {
        val loader = View::class.java.classLoader
        val rootType = Class.forName("android.view.ViewRootImpl", false, loader)
        val drawableType = Class.forName("com.android.internal.graphics.drawable.BackgroundBlurDrawable", false, loader)
        require(Drawable::class.java.isAssignableFrom(drawableType) && drawableType.classLoader === loader)
        fun method(type: Class<*>, name: String, result: Class<*>, vararg args: Class<*>): Method =
            type.getDeclaredMethod(name, *args).also { require(it.returnType == result); it.isAccessible = true }
        Contract(method(View::class.java,"getViewRootImpl",rootType),
            method(rootType,"createBackgroundBlurDrawable",drawableType),
            method(drawableType,"setBlurRadius",Void.TYPE,Integer.TYPE),
            method(drawableType,"setCornerRadius",Void.TYPE,Float::class.javaPrimitiveType!!,
                Float::class.javaPrimitiveType!!,Float::class.javaPrimitiveType!!,Float::class.javaPrimitiveType!!),
            method(drawableType,"setColor",Void.TYPE,Integer.TYPE))
    }.getOrNull()
    private val hosts = IdentityHashMap<MaterialCardView, Host>()
    private var blocked = contract == null
    private var closed = false
    private var reported = false
    val available: Boolean get() = !blocked && !closed

    fun update(card: MaterialCardView, enabled: Boolean, fallback: () -> Unit): Boolean {
        check(!closed)
        if (!enabled || blocked) { release(card); return !blocked }
        val host = hosts[card] ?: Host(card, fallback).also {
            check(hosts.size < 64) { "玻璃区域数量超过预算" }
            hosts[card] = it
        }
        host.fallback = fallback
        host.attach()
        return !blocked
    }
    fun release(card: MaterialCardView) {
        val host = hosts[card] ?: return
        host.release()
        hosts.remove(card)
    }
    private fun bind(host: Host) {
        if (blocked || closed || host.released || !host.isAttachedToWindow) return
        try {
            check(host.isHardwareAccelerated)
            val methods = requireNotNull(contract)
            val drawable = host.blur ?: run {
                val root = requireNotNull(methods.root.invoke(host))
                (methods.create.invoke(root) as Drawable).also { host.blur = it }
            }
            val card = host.card
            val bounds = RectF(0f,0f,card.width.toFloat(),card.height.toFloat())
            val model = card.shapeAppearanceModel
            val corners = floatArrayOf(model.topLeftCornerSize.getCornerSize(bounds),
                model.topRightCornerSize.getCornerSize(bounds),model.bottomLeftCornerSize.getCornerSize(bounds),
                model.bottomRightCornerSize.getCornerSize(bounds))
            if (corners.all { it <= 0f }) corners.fill(card.radius)
            val color = card.cardBackgroundColor.defaultColor
            if (host.appliedColor != color || host.appliedCorners?.contentEquals(corners) != true) {
                methods.radius.invoke(drawable,40)
                methods.corners.invoke(drawable,corners[0],corners[1],corners[2],corners[3])
                methods.color.invoke(drawable,color)
                host.appliedColor = color; host.appliedCorners = corners
            }
            if (host.background !== drawable) host.background = drawable
            var alpha = 1f; var current: View? = host
            while (current != null) {
                if (current.visibility != View.VISIBLE) { alpha = 0f; break }
                alpha *= current.alpha; current = current.parent as? View
            }
            drawable.alpha = (alpha * 255).roundToInt().coerceIn(0,255)
        } catch (error: Throwable) { disable(error) }
    }
    private fun disable(error: Throwable) {
        blocked = true
        if (!reported) {
            reported = true
            android.util.Log.e("HukoriScreenTools", "Card blur unavailable; retained owners will be released by their component", error)
        }
        hosts.values.toList().forEach { host ->
            try { host.scheduleFallback() } catch (_: Throwable) { /* Keep the failed owner for close. */ }
        }
    }
    private inner class Host(val card: MaterialCardView, var fallback: () -> Unit) : View(card.context) {
        val overlapping = card.getHasOverlappingRendering()
        var released = false
        var blur: Drawable? = null
        var appliedColor: Int? = null
        var appliedCorners: FloatArray? = null
        var observer: ViewTreeObserver? = null
        private var attachedPending = false
        private var fallbackPending = false
        private val draw = ViewTreeObserver.OnPreDrawListener {
            try { place(); bind(this) } catch (error: Throwable) { disable(error) }
            true
        }
        private val attachWork = Runnable {
            attachedPending = false
            try {
                if (!released && !closed && !blocked && parent == null) card.addView(this,0,ViewGroup.LayoutParams(0,0))
            } catch (error: Throwable) { disable(error) }
        }
        private val fallbackWork = Runnable {
            fallbackPending = false
            if (!released) {
                // Both attempts run even if the fallback background is rejected. A failed
                // removal stays reachable; do not repost cleanup from its own callback.
                val cleanup = HukoriCleanup()
                cleanup.attempt { fallback() }
                cleanup.attempt { this@HukoriCardBlur.release(card) }
                try { cleanup.finish() } catch (error: Throwable) {
                    android.util.Log.e("HukoriScreenTools", "Card blur cleanup remains owned", error)
                }
            }
        }
        init { isClickable = false; isFocusable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        fun attach() {
            card.forceHasOverlappingRendering(false)
            if (parent == null && !attachedPending) {
                if (card.isInLayout) { attachedPending = card.post(attachWork) } else attachWork.run()
            }
            if (isAttachedToWindow) bind(this)
        }
        fun scheduleFallback() {
            if (!fallbackPending && !released) { fallbackPending = card.post(fallbackWork) }
        }
        override fun onMeasure(w: Int, h: Int) { setMeasuredDimension(0,0) }
        private fun place() {
            if (card.width > 0 && card.height > 0 && (left != 0 || top != 0 || width != card.width || height != card.height))
                layout(0,0,card.width,card.height)
        }
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (released || closed || blocked) return
            try {
                observer = viewTreeObserver
                observer!!.addOnPreDrawListener(draw)
                place(); bind(this)
            } catch (error: Throwable) { disable(error) }
        }
        private fun clearDrawable() {
            val cleanup = HukoriCleanup()
            cleanup.attempt { observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(draw); observer = null }
            // AOSP Aggregator removes a region on invisible/zero-alpha. Dropping the
            // Drawable reference alone leaves it alive in the ViewRoot's region set.
            cleanup.attempt {
                blur?.setVisible(false,false)
                background = null; blur = null; appliedColor = null; appliedCorners = null
            }
            cleanup.finish()
        }
        override fun onDetachedFromWindow() {
            try { clearDrawable(); card.forceHasOverlappingRendering(overlapping) }
            catch (error: Throwable) { disable(error) }
            try { super.onDetachedFromWindow() } catch (error: Throwable) { disable(error) }
        }
        fun release() {
            released = true
            card.removeCallbacks(attachWork); attachedPending = false
            card.removeCallbacks(fallbackWork); fallbackPending = false
            val cleanup = HukoriCleanup()
            cleanup.attempt { clearDrawable() }
            cleanup.attempt { card.forceHasOverlappingRendering(overlapping) }
            cleanup.attempt { if (parent === card) card.removeView(this) }
            cleanup.finish()
        }
    }
    override fun close() {
        closed = true
        val cleanup = HukoriCleanup()
        hosts.keys.toList().forEach { card -> cleanup.attempt { release(card) } }
        cleanup.finish()
    }
}
