package com.hewei.hukori.dialog

import android.app.Dialog
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.lifecycle.*
import androidx.navigationevent.*
import androidx.savedstate.*

/** AndroidX owners confined to this window's Looper. No process-wide dispatcher override. */
@Suppress("RestrictedApi", "VisibleForTests")
internal class HukoriComposeDialog(context: Context, private val ui: Handler,
    private val back: () -> Unit, private val activity: () -> Unit = {},
    private val failed: (Throwable) -> Unit) : Dialog(context, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar),
    LifecycleOwner, SavedStateRegistryOwner, NavigationEventDispatcherOwner {
    private fun ownerThread() { check(Looper.myLooper() === ui.looper) { "Window owner accessed from another Looper" } }
    private val registry = LifecycleRegistry.createUnsafe(this)
    override val lifecycle: Lifecycle = object : Lifecycle() {
        override val currentState get() = registry.currentState
        override fun addObserver(observer: LifecycleObserver) { ownerThread(); registry.addObserver(observer) }
        override fun removeObserver(observer: LifecycleObserver) { ownerThread(); registry.removeObserver(observer) }
    }
    private val state = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = state.savedStateRegistry
    override val navigationEventDispatcher = NavigationEventDispatcher()
    private val direct = DirectNavigationEventInput()
    private val rootBack = object : NavigationEventHandler<NavigationEventInfo>(NavigationEventInfo.None, true) {
        override fun onBackCompleted() { back() }
    }
    private var nativeBack: Any? = null
    private var stopped = false
    private var navigationDisposed = false
    private val _backProgress = mutableFloatStateOf(0f)
    val backProgress: State<Float> get() = _backProgress
    fun stopInteraction() { ownerThread(); stopped = true }
    init {
        ownerThread()
        navigationEventDispatcher.addInput(direct)
        navigationEventDispatcher.addHandler(rootBack)
    }
    override fun setContentView(view: View) {
        ownerThread()
        requireNotNull(window).decorView.apply {
            setViewTreeLifecycleOwner(this@HukoriComposeDialog)
            setViewTreeSavedStateRegistryOwner(this@HukoriComposeDialog)
            setViewTreeNavigationEventDispatcherOwner(this@HukoriComposeDialog)
        }
        super.setContentView(view)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        ownerThread(); super.onCreate(savedInstanceState)
        state.performRestore(savedInstanceState)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }
    override fun onStart() {
        ownerThread(); super.onStart()
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        if (Build.VERSION.SDK_INT >= 34) nativeBack = Api34.register(this)
        else if (Build.VERSION.SDK_INT >= 33) nativeBack = Api33.register(this) { dispatchBack() }
    }
    override fun onStop() {
        ownerThread()
        try { disposeOwners() } finally { super.onStop() }
    }
    /** Also used after partial creation / failed show, where Dialog never invokes onStop. */
    fun disposeOwners() {
        ownerThread(); stopped = true
        var failure: Throwable? = null
        fun release(block: () -> Unit) { try { block() } catch (t: Throwable) {
            if (failure == null) failure = t else if (failure !== t) failure!!.addSuppressed(t)
        } }
        release { if (Build.VERSION.SDK_INT >= 33) nativeBack?.let { Api33.unregister(this, it) }; nativeBack = null }
        release {
            if (registry.currentState == Lifecycle.State.INITIALIZED) registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            if (registry.currentState != Lifecycle.State.DESTROYED) registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        release { if (!navigationDisposed) { navigationEventDispatcher.dispose(); navigationDisposed = true } }
        failure?.let { throw it }
    }
    fun removeWindow() {
        ownerThread(); stopInteraction(); setOnDismissListener(null)
        dismiss()
        // A failed add/show may attach the decor before Dialog sets its mShowing flag.
        val decor = window?.peekDecorView()
        if (decor?.isAttachedToWindow == true) requireNotNull(window).windowManager.removeViewImmediate(decor)
        disposeOwners()
    }
    @Deprecated("Platform compatibility below API 33")
    override fun onBackPressed() = dispatchBack()
    private fun dispatchBack() {
        onOwner { direct.backCompleted() }
    }
    private fun onOwner(action: () -> Unit) {
        if (Looper.myLooper() !== ui.looper) { ui.post { onOwner(action) }; return }
        if (!stopped) runCatching(action).onFailure(failed)
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean = try {
        ownerThread(); if (stopped) true else { activity(); super.dispatchTouchEvent(event) }
    } catch (t: Throwable) { failed(t); true }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = try {
        ownerThread(); if (stopped) true else { activity(); super.dispatchKeyEvent(event) }
    } catch (t: Throwable) { failed(t); true }
    @androidx.annotation.RequiresApi(33)
    private object Api33 {
        fun register(dialog: Dialog, back: () -> Unit): Any {
            val callback = android.window.OnBackInvokedCallback { back() }
            dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            return callback
        }
        fun unregister(dialog: Dialog, callback: Any) = dialog.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback as android.window.OnBackInvokedCallback)
    }
    @androidx.annotation.RequiresApi(34)
    private object Api34 {
        fun register(dialog: HukoriComposeDialog): Any {
            fun event(value: android.window.BackEvent) = NavigationEvent(
                swipeEdge=value.swipeEdge, progress=value.progress, touchX=value.touchX, touchY=value.touchY)
            val callback = object : android.window.OnBackAnimationCallback {
                override fun onBackStarted(backEvent: android.window.BackEvent) {
                    val snapshot = event(backEvent)
                    dialog.onOwner {
                        dialog._backProgress.floatValue = snapshot.progress
                        dialog.direct.backStarted(snapshot)
                    }
                }
                override fun onBackProgressed(backEvent: android.window.BackEvent) {
                    val snapshot = event(backEvent)
                    dialog.onOwner {
                        dialog._backProgress.floatValue = snapshot.progress
                        dialog.direct.backProgressed(snapshot)
                    }
                }
                override fun onBackCancelled() = dialog.onOwner {
                    dialog._backProgress.floatValue = 0f
                    dialog.direct.backCancelled()
                }
                override fun onBackInvoked() = dialog.onOwner {
                    dialog._backProgress.floatValue = 0f
                    dialog.direct.backCompleted()
                }
            }
            dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            return callback
        }
    }
}
