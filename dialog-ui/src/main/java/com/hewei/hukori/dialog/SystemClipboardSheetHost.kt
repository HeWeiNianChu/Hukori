package com.hewei.hukori.dialog

import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.SnackbarDuration
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** The window owns its own menu layer. Inline full-size popups would consume the row's text width. */
@Composable
fun ClipboardWindowScaffold(content: @Composable (PaddingValues) -> Unit) {
    val menus = remember { TopLayerState() }
    CompositionLocalProvider(LocalTopLayer provides menus) {
        Box(Modifier.fillMaxSize()) {
            Scaffold(containerColor = androidx.compose.ui.graphics.Color.Transparent, content = content)
            TopLayerHost(menus)
        }
    }
}

/** One session at a time; a paste starts only after its real window has been removed. */
class SystemClipboardSheetHost(
    private val ui: Handler,
    private val windows: HukoriWindowFactory,
    private val currentUser: () -> Int,
    private val composeStarting: () -> Unit,
    private val report: (Throwable) -> Unit,
) : AutoCloseable {
    data class Options(val user: Int, val windowType: Int, val secure: Boolean, val heightPercent: Int,
        val theme: String, val initialTab: String, val clickAction: String, val appearance: AppearancePreferences)
    data class Selection(val id: String = "", val paste: Boolean = false)
    private val closed = AtomicBoolean()
    private val occupied = AtomicBoolean()
    private val closedSignal = CompletableFuture<Unit>()
    private var session: Session? = null // UI Looper only
    fun isIdle() = !occupied.get()
    fun show(options: Options, port: GlobalClipboardPort,
        cancelApply: () -> Unit, apply: (Selection) -> CompletableFuture<Map<String, Any?>>,
        shown: () -> Unit, selected: (Map<String, Any?>) -> Unit,
        complete: (Result<Map<String, Any?>>) -> Unit): AutoCloseable {
        check(!closed.get() && occupied.compareAndSet(false, true)) { "剪贴板面板尚未退出" }
        val cancelled = AtomicBoolean()
        val handle = java.util.concurrent.atomic.AtomicReference<Session?>()
        if (!ui.post {
            if (closed.get() || cancelled.get()) {
                occupied.set(false); complete(Result.success(mapOf("action" to "dismissed"))); notifyClosed()
            } else {
                val owner = Session(options, port, cancelApply, apply, shown, selected, complete)
                session = owner; handle.set(owner)
                try { owner.show() } catch (failure: Throwable) { owner.fail(failure) }
            }
        }) { occupied.set(false); error("窗口线程已退出") }
        return AutoCloseable {
            cancelled.set(true)
            check(ui.post { handle.get()?.takeIf { session === it }?.dismiss(immediate = true) }) { "窗口线程已退出，面板资源尚未释放" }
        }
    }
    fun reset() { check(ui.post { session?.dismiss(immediate = true) }) }
    override fun close() { closed.set(true); check(ui.post { session?.dismiss(immediate = true); notifyClosed() }) }
    fun whenClosed(action: () -> Unit) { closedSignal.thenRun(action) }
    private fun notifyClosed() { if (closed.get() && !occupied.get()) closedSignal.complete(Unit) }

    private inner class Session(val options: Options, port: GlobalClipboardPort,
        val cancelApply: () -> Unit, val apply: (Selection) -> CompletableFuture<Map<String, Any?>>,
        val shown: () -> Unit, val selectedResult: (Map<String, Any?>) -> Unit, val complete: (Result<Map<String, Any?>>) -> Unit) {
        val state = ClipboardHistoryUiState(port, AndroidUiDispatcher.CurrentThread) { message -> stateMessage(message) }
        private var dialog: HukoriComposeDialog? = null
        private var composition: HukoriComposition? = null
        private var lease: HukoriWindowLease? = null
        private var visible by mutableStateOf(false)
        private var active by mutableStateOf(true)
        private var expanded by mutableStateOf(false)
        private var selection: Selection? = null
        private var applying = false
        private var ending = false
        private var stateClosing = false
        private var stateClosed = false
        private var result: Result<Map<String, Any?>>? = null
        private var reportedShown = false
        private var delivered = false
        init {
            state.filter(GlobalClipboardQuery(scope = if (options.initialTab == "PINNED") GlobalClipboardScope.PINNED else GlobalClipboardScope.DEFAULT,
                kinds = if (options.initialTab == "IMAGE") setOf(GlobalClipboardEntryKind.IMAGE) else emptySet()))
        }
        private fun stateMessage(message: String) { if (!ending) state.showNotice(message) }
        fun show() {
            check(!ending && options.user == currentUser()) { "用户已切换" }
            val acquired = windows.acquire(options.user, 0, options.windowType)
            lease = acquired
            val context = object : ContextWrapper(acquired.context) {
                override fun getResources() = acquired.resources.resources
                override fun getAssets() = acquired.resources.assets
                override fun getClassLoader() = SystemClipboardSheetHost::class.java.classLoader!!
            }
            composeStarting()
            val owned = HukoriComposeDialog(context, ui, ::requestDismiss, failed = ::fail)
            dialog = owned
            owned.requestWindowFeature(Window.FEATURE_NO_TITLE)
            val window = requireNotNull(owned.window)
            window.setType(options.windowType)
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            if (options.secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            owned.setCancelable(true)
            owned.setCanceledOnTouchOutside(false)
            owned.setOnDismissListener { if (active) dismiss(immediate = true) }
            val rendering = HukoriComposition(owned.context, ui, ::fail, ::retireWindow)
            composition = rendering
            active = true; state.interactive = true
            rendering.content {
                val mode = parseThemeModeOrDefault(if (options.theme == "APP") options.appearance.themeMode else options.theme)
                HukoriAppTheme(themeMode = mode, appearance = options.appearance) {
                    val dark = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.background.luminance() < .5f
                    DisposableEffect(window, dark) {
                        val listener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                            if (focused) window.applyHukoriSystemBarAppearance(dark)
                        }
                        window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(listener)
                        window.applyHukoriSystemBarAppearance(dark)
                        onDispose { window.decorView.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(listener) }
                    }
                    val original = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(original.density, original.fontScale.coerceIn(.85f, 1.25f)),
                        LocalHukoriContentActive provides active) {
                        ClipboardWindowScaffold { _ ->
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                val targetHeight = if (expanded) maxHeight * .82f else minOf(maxHeight * (options.heightPercent / 100f), 460.dp)
                                val height = minOf(targetHeight, maxHeight * .85f)
                                // Observe only upward drags begun on the native 24dp handle.
                                // Downward drags retain Miuix's dismissal and velocity handling.
                                val handle = Modifier.pointerInput(Unit) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                        if (down.position.y <= 24.dp.toPx()) {
                                            var expandedByGesture = false
                                            do {
                                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                                val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                                                if (active && !expandedByGesture && pointer.position.y - down.position.y < -36.dp.toPx()) {
                                                    expanded = true
                                                    expandedByGesture = true
                                                }
                                                if (expandedByGesture) pointer.consume()
                                            } while (event.changes.any { it.pressed })
                                        }
                                    }
                                }
                                val sheet: @Composable () -> Unit = {
                                    // A child editor/search owns Back before the native sheet handler.
                                    // Otherwise Miuix animates the whole sheet away before our state
                                    // machine can return to the list.
                                    val backState = rememberNavigationEventState(currentInfo = NavigationEventInfo.None)
                                    NavigationBackHandler(state = backState,
                                        isBackEnabled = active && !state.canDismiss,
                                        onBackCompleted = { if (active) state.back() })
                                    Column(Modifier.hukoriAnimatedHeight(expanded).height((height - 24.dp).coerceAtLeast(48.dp)).fillMaxWidth().navigationBarsPadding().drawWithContent {
                                        drawContent()
                                        if (visible && active && !reportedShown) {
                                            reportedShown = true
                                            ui.post { if (!ending && active && session === this@Session) shown() }
                                        }
                                    }) {
                                        ClipboardSheetContent(state, true, Modifier.weight(1f).fillMaxWidth(),
                                            expand = { expanded = true }, collapse = { if (expanded) expanded = false else requestDismiss() }, select = { entry, paste ->
                                            if (active && !state.busy) {
                                                selection = Selection(entry.id, paste ?: (options.clickAction != "COPY_AND_CLOSE"))
                                                active = false; state.interactive = false; visible = false
                                            }
                                        })
                                    }
                                }
                                if (LocalAppearance.current.menusUseGlass) {
                                    GlassBottomSheet(show = visible, backdrop = null, modifier = handle, allowDismiss = state.canDismiss,
                                        onDismissRequest = ::requestDismiss,
                                        onDismissFinished = ::removeWindow, cornerRadius = 24.dp,
                                        insideMargin = DpSize.Zero, renderInRootScaffold = false) { padding ->
                                        Box(Modifier.padding(padding)) { sheet() }
                                    }
                                } else {
                                    OverlayBottomSheet(show = visible, modifier = handle, allowDismiss = state.canDismiss,
                                        onDismissRequest = ::requestDismiss,
                                        onDismissFinished = ::removeWindow, cornerRadius = 24.dp,
                                        insideMargin = DpSize.Zero, renderInRootScaffold = false, content = sheet)
                                }
                            }
                        }
                    }
                }
                LaunchedEffect(Unit) { visible = true }
            }
            owned.setContentView(rendering.view)
            owned.show(); window.setLayout(-1, -1)
        }
        /** The sheet has retired before this non-focusable, non-touchable feedback window appears. */
        private fun showFeedback(message: String) {
            val acquired = windows.acquire(options.user, 0, options.windowType)
            lease = acquired
            val context = object : ContextWrapper(acquired.context) {
                override fun getResources() = acquired.resources.resources
                override fun getAssets() = acquired.resources.assets
                override fun getClassLoader() = SystemClipboardSheetHost::class.java.classLoader!!
            }
            val owned = HukoriComposeDialog(context, ui, {}, failed = ::fail)
            dialog = owned
            owned.requestWindowFeature(Window.FEATURE_NO_TITLE)
            val window = requireNotNull(owned.window)
            window.setType(options.windowType)
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            if (options.secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            window.setGravity(android.view.Gravity.BOTTOM)
            val rendering = HukoriComposition(owned.context, ui, ::fail, ::retireWindow)
            composition = rendering
            rendering.content {
                val mode = parseThemeModeOrDefault(if (options.theme == "APP") options.appearance.themeMode else options.theme)
                HukoriAppTheme(themeMode = mode, appearance = options.appearance) {
                    val snackbar = remember { SnackbarHostState() }
                    SnackbarHost(snackbar, Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp))
                    LaunchedEffect(Unit) {
                        snackbar.showSnackbar(message, duration = SnackbarDuration.Short)
                        ui.post { if (dialog === owned) removeWindow() }
                    }
                }
            }
            owned.setContentView(rendering.view)
            owned.show()
            window.setLayout(-1, -2)
        }

        private fun requestDismiss() {
            if (active && !state.back()) dismiss()
        }
        fun dismiss(immediate: Boolean = false) {
            if (delivered) return
            ending = true
            cancelApply()
            val wasVisible = visible
            active = false; state.interactive = false; visible = false
            if (result == null) result = Result.success(mapOf("action" to "dismissed"))
            // Ordinary dismissal retains the native exit motion; external cancellation must
            // also retire successfully when no further animation frame can be delivered.
            if (immediate || !wasVisible) removeWindow()
        }
        fun fail(failure: Throwable) {
            report(failure)
            result = Result.failure(failure)
            dismiss(immediate = true)
        }
        private fun removeWindow() {
            active = false
            try {
                dialog?.stopInteraction()
                dialog?.removeWindow()
                dialog = null
                composition?.close()
                retireWindow()
            } catch (failure: Throwable) { report(failure) /* Retain owner for explicit cleanup retry. */ }
        }
        private fun retireWindow() {
            if (dialog != null || composition?.isRetired == false || delivered) return
            composition = null
            try { lease?.close(); lease = null } catch (failure: Throwable) { report(failure); return }
            val selected = selection
            if (!ending && selected != null && !applying) {
                selection = null; applying = true
                try {
                    apply(selected).whenComplete { value, failure ->
                        check(ui.post {
                            applying = false
                            if (failure != null) { result = Result.failure(failure); ending = true }
                            else {
                                result = Result.success(value)
                                selectedResult(value)
                            }
                            if (!ending && selected.paste && options.clickAction == "PASTE_KEEP_OPEN" && options.user == currentUser()) {
                                state.showNotice(value["message"]?.toString() ?: "已粘贴")
                                try { show() } catch (error: Throwable) { fail(error) }
                            } else {
                                ending = true
                                val message = value?.get("message")?.toString()
                                if (failure == null && !message.isNullOrEmpty() && options.user == currentUser()) {
                                    try { showFeedback(message) } catch (error: Throwable) { fail(error) }
                                } else retireWindow()
                            }
                        })
                    }
                } catch (failure: Throwable) { applying = false; fail(failure) }
                return
            }
            if (!ending || applying) return
            if (!stateClosing) {
                stateClosing = true
                state.whenClosed { check(ui.post { stateClosed = true; retireWindow() }) }
            }
            if (!stateClosed) {
                // Repeated explicit dismissal can retry a failed subscription/draft cleanup.
                state.close()
                return
            }
            delivered = true; if (session === this) session = null; occupied.set(false)
            complete(result ?: Result.success(mapOf("action" to "dismissed")))
            notifyClosed()
        }
    }
}
