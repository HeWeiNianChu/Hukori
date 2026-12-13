package com.hewei.hukori.ui

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventHandler
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.hewei.hukori.ui.editor.EditorSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow

internal val LocalNodeNavigate = staticCompositionLocalOf<(Route)->Unit> { {} }

internal val LocalEntryActive = compositionLocalOf { true }
// The stack changes on every push/pop. Track only EntryInteraction readers, so a
// top change does not invalidate every retained page under NavigationInteractionHost.
private val LocalTopRoute = compositionLocalOf<top.yukonga.miuix.kmp.nav.core.NavKey?> { null }
private val LocalInteractionOwner = staticCompositionLocalOf<androidx.navigationevent.NavigationEventDispatcherOwner?> { null }
private val LocalInteractionLifecycle = staticCompositionLocalOf<Lifecycle?> { null }

/** Back ownership follows the logical stack. A spring's remaining frames never consume a gesture. */
@Composable internal fun NavigationInteractionHost(top: top.yukonga.miuix.kmp.nav.core.NavKey?, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalTopRoute provides top,
        LocalInteractionOwner provides LocalNavigationEventDispatcherOwner.current,
        LocalInteractionLifecycle provides LocalLifecycleOwner.current.lifecycle, content = content)
}

internal val LocalEditorSessions = staticCompositionLocalOf<MutableMap<Route.ScriptEditor, EditorSession>> { error("Editor navigation host missing") }

/** Only transient UI consumes back here. Ordinary pages delegate the full gesture to NavDisplay. */
@Composable internal fun TransientBackHandler(enabled: Boolean, onBack: () -> Unit) {
    val lifecycle by (LocalInteractionLifecycle.current ?: LocalLifecycleOwner.current.lifecycle).currentStateAsState()
    NavigationBackHandler(state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = enabled && LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current && lifecycle.isAtLeast(Lifecycle.State.STARTED), onBackCompleted = onBack)
}

/** Native input can precede the next composition. Update the exit guard on the same main-thread
 * emission, so a rapid back cannot start a navigation gesture that the dirty document must veto. */
@Composable internal fun LiveEditBackHandler(changes: Flow<*>, modified: () -> Boolean,
    enabled: Boolean = true, busy: Boolean = false, onBack: () -> Unit) {
    val dispatcher = LocalNavigationEventDispatcherOwner.current!!.navigationEventDispatcher
    val lifecycle = LocalInteractionLifecycle.current ?: LocalLifecycleOwner.current.lifecycle
    val active = LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current
    val currentModified by rememberUpdatedState(modified)
    val currentBack by rememberUpdatedState(onBack)
    DisposableEffect(dispatcher, lifecycle, changes, enabled, busy, active) {
        val handler = object : NavigationEventHandler<NavigationEventInfo>(NavigationEventInfo.None, isBackEnabled = false) {
            override fun onBackCompleted() = currentBack()
        }
        fun refresh() {
            handler.isBackEnabled = active && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                (busy || (enabled && currentModified()))
        }
        refresh()
        dispatcher.addHandler(handler)
        val observer = LifecycleEventObserver { _, _ -> refresh() }
        lifecycle.addObserver(observer)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { changes.collect { refresh() } }
        onDispose { scope.cancel(); lifecycle.removeObserver(observer); handler.remove() }
    }
}

/** Covered entries retain their composition/state but must not expose editable accessibility nodes. */
internal inline fun <reified T : top.yukonga.miuix.kmp.nav.core.NavKey> top.yukonga.miuix.kmp.nav.core.NavEntryBuilder.visibleEntry(
    noinline content: @Composable (T) -> Unit,
) {
    entry<T> { route ->
        EntryInteraction(route) { content(route) }
    }
}

@PublishedApi
@Composable internal fun EntryInteraction(route: top.yukonga.miuix.kmp.nav.core.NavKey, content: @Composable () -> Unit) {
    val top = LocalTopRoute.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active = if (top == null) lifecycle.isAtLeast(Lifecycle.State.RESUMED) else top == route
    val root = LocalInteractionOwner.current
    // Miuix's depth-scoped dispatcher is disabled while the revealed page settles from d > 0.
    // Keep the same parent processor, with a child enabled by stack ownership instead of depth.
    val owner = remember(root) { root?.let { parent -> object : androidx.navigationevent.NavigationEventDispatcherOwner {
        override val navigationEventDispatcher = androidx.navigationevent.NavigationEventDispatcher(parent = parent.navigationEventDispatcher)
    } } }
    SideEffect { owner?.navigationEventDispatcher?.isEnabled = active }
    DisposableEffect(owner) { onDispose {
        // The parent recursively disposes children before Compose may forget their entries.
        try { owner?.navigationEventDispatcher?.dispose() }
        catch(error: IllegalStateException) { if(error.message != "This NavigationEventDispatcher has already been disposed and cannot be used.") throw error }
    } }
    CompositionLocalProvider(LocalEntryActive provides active,
        LocalNavigationEventDispatcherOwner provides (owner ?: requireNotNull(LocalNavigationEventDispatcherOwner.current))) {
        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().then(
            if (active) androidx.compose.ui.Modifier else androidx.compose.ui.Modifier.clearAndSetSemantics {})) { content() }
    }
}
