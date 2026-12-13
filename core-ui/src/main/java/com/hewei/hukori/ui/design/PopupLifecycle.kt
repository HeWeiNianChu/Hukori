package com.hewei.hukori.ui.design

import androidx.compose.runtime.*

/** Dispatch at the click, once per presentation. Exit/disposal never runs business work. */
@Stable class PopupAction {
    var pending by mutableStateOf(false); private set
    private var active = true
    internal fun deactivate() { active = false }
    fun execute(action: () -> Unit): Boolean {
        if (!active || pending) return false
        pending = true
        try { action() } catch (failure: Throwable) { pending = false; throw failure }
        return true
    }
    fun finish() { pending = false }
}

internal class PopupPresentation {
    var shown = false
    var action = PopupAction()
    fun current(show: Boolean): PopupAction {
        if (show && !shown) { action.deactivate(); action = PopupAction() }
        if (!show) action.deactivate()
        shown = show
        return action
    }
}

@Composable fun rememberPopupAction(show: Boolean): PopupAction {
    val presentation = remember { PopupPresentation() }
    DisposableEffect(presentation) { onDispose { presentation.action.deactivate() } }
    // A reopened popup owns a new guard; the previous exit callback cannot reset it.
    return presentation.current(show)
}

/** Retain outgoing content independently from the timing of its operation. */
@Composable fun <T> rememberPopupSnapshot(show: Boolean, value: T): T {
    var retained by remember { mutableStateOf(value) }
    if (show) SideEffect { retained = value }
    return if (show) value else retained
}
