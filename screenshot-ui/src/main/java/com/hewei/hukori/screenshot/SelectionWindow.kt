package com.hewei.hukori.screenshot

import android.content.Context
import android.content.ContextWrapper
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.view.*
import androidx.appcompat.view.ContextThemeWrapper
import com.hewei.hukori.model.ScreenshotRect
import com.hewei.hukori.model.ScreenshotSpec
import com.hewei.hukori.screenshot.selection.HukoriSelectionCallback
import com.hewei.hukori.screenshot.selection.HukoriSelectionView
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** Window identity comes from the host; only resources/theme/class loading come from the module. */
internal fun screenshotContext(host: Context, module: Context): Context = ContextThemeWrapper(object: ContextWrapper(host) {
    override fun getResources() = module.resources
    override fun getAssets() = module.assets
    override fun getClassLoader() = HukoriSelectionView::class.java.classLoader!!
    override fun getTheme(): android.content.res.Resources.Theme = module.resources.newTheme().apply { applyStyle(R.style.HukoriScreenshotTheme,true) }
}, R.style.HukoriScreenshotTheme)

internal class SelectionWindow(context: Context, module: Context, private val spec: ScreenshotSpec,
    private val io: Executor, private val selected: (ScreenshotRect) -> Unit, private val cancel: () -> Unit,
    private val failed: (Throwable) -> Unit, private val requestId: String, private val retired: () -> Unit) : AutoCloseable {
    private val ui=android.os.Handler(Looper.myLooper() ?: error("Window Looper required"))
    private val manager=context.getSystemService(WindowManager::class.java)
    private val done=AtomicBoolean()
    private var attached=false
    private var committing=false
    private var hidden=false
    private var notified=false
    val isRetired get() = !attached && !committing && done.get()
    private var revision=0L
    private val view=HukoriSelectionView(screenshotContext(context,module)).apply {
        needDoubleCheck=spec.confirmSelection
        haptics=spec.feedback.effective().vibration
        isFocusableInTouchMode=true
        contentDescription="选择截图区域"
        systemUiVisibility=View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        setOnKeyListener { _,code,event ->
            if(code==android.view.KeyEvent.KEYCODE_BACK && event.action==android.view.KeyEvent.ACTION_UP) { cancel();true } else false
        }
        inspireViewCallBack=object: HukoriSelectionCallback {
            override fun onDragUp(dragSelectRect: Rect) = confirm(dragSelectRect)
            override fun onSaveImage(dragSelectRect: Rect, isPress: Boolean) = confirm(dragSelectRect)
            override fun onDragCancel() = cancel()
        }
    }
    private val frame = object : android.widget.FrameLayout(view.context) {
        private fun report(error: Throwable) { ui.post { runCatching { failed(error) }.onFailure { android.util.Log.e("HukoriScreenshot", "Selection failure cleanup", it) } } }
        override fun onMeasure(width: Int, height: Int) { try { super.onMeasure(width, height) } catch (t: Throwable) { setMeasuredDimension(0, 0); report(t) } }
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) { try { super.onLayout(changed, left, top, right, bottom) } catch (t: Throwable) { report(t) } }
        override fun dispatchDraw(canvas: android.graphics.Canvas) { if (!done.get()) try { super.dispatchDraw(canvas) } catch (t: Throwable) { report(t) } }
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = if (done.get() || committing) true else try { super.dispatchTouchEvent(event) } catch (t: Throwable) { report(t); true }
    }.apply { addView(view, android.widget.FrameLayout.LayoutParams(-1, -1)) }
    fun show() {
        check(Looper.myLooper()===ui.looper)
        val flags=WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        val params=WindowManager.LayoutParams(-1,-1,spec.windowType,flags,PixelFormat.TRANSLUCENT).apply {
            gravity=Gravity.TOP or Gravity.LEFT
            title="HukoriScreenshotSelection:$requestId"
            if(Build.VERSION.SDK_INT>=28) layoutInDisplayCutoutMode=WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if(Build.VERSION.SDK_INT>=30) { setFitInsetsTypes(0); layoutInDisplayCutoutMode=WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        }
        com.hewei.hukori.ipc.HukoriWindowCapture.prepareScreenshotWindow(frame.context, params)
        androidx.core.view.OneShotPreDrawListener.add(view) {
            view.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        }
        try { manager.addView(frame,params);attached=true }
        catch(t:Throwable) { attached=frame.isAttachedToWindow || frame.parent!=null;throw t }
        view.requestFocus()
    }
    fun displayChanged() {
        revision++
        if(!committing && !done.get()) { view.clear();view.showScreenShotFab(View.VISIBLE) }
    }
    private fun confirm(rect: Rect) {
        if(done.get() || committing)return
        try {
            val offset=IntArray(2);view.getLocationOnScreen(offset)
            val chosen=ScreenshotRect(rect.left+offset[0],rect.top+offset[1],rect.right+offset[0],rect.bottom+offset[1])
            require(chosen.width>0 && chosen.height>0) { "请选择非空区域" }
            val selectedRevision=revision
            val selectedWidth=view.width;val selectedHeight=view.height
            committing=true;view.setInteractionEnabled(false)
            SurfaceCommitBarrier.hide(listOf(frame),io,ui) { result ->
                committing=false;hidden=result.isSuccess
                val cancelled=done.getAndSet(true)
                try { removeAndRetire() } catch(t:Throwable) { failed(t);return@hide }
                if(!cancelled) result.fold({
                    if(selectedRevision!=revision || view.width!=selectedWidth || view.height!=selectedHeight)failed(IllegalStateException("屏幕方向或尺寸已改变，请重新框选"))
                    else selected(chosen)
                },{failed(it)})
            }
        } catch(t: Throwable) { runCatching { close() }.onFailure(t::addSuppressed);failed(t) }
    }
    private fun removeAndRetire() {
        if(attached) { manager.removeViewImmediate(frame);attached=false }
        if(!notified) { retired();notified=true }
    }
    override fun close() {
        done.set(true)
        if(committing)return
        if(!attached || hidden) { removeAndRetire();return }
        committing=true
        SurfaceCommitBarrier.hide(listOf(frame),io,ui) { result ->
            committing=false;hidden=result.isSuccess
            try { removeAndRetire() } catch(t:Throwable) { failed(t);return@hide }
            result.exceptionOrNull()?.let { android.util.Log.e("HukoriScreenshot","Cancelled selection Surface hide failed",it) }
        }
    }
}
