package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventHandler
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner

/** Ordinary-back fallback when the platform switch is unavailable. */
internal class AppearanceBackRelay(private val predictiveEnabled: () -> Boolean) :
    NavigationEventHandler<NavigationEventInfo>(NavigationEventInfo.None, isBackEnabled = false) {
    private var forwardingProgress = false
    private val forwardingInput = object : NavigationEventInput() {
        override fun onHasEnabledHandlersChanged(hasEnabledHandlers: Boolean) {
            isBackEnabled = hasEnabledHandlers
        }
        fun start(event: NavigationEvent) = dispatchOnBackStarted(event)
        fun progress(event: NavigationEvent) = dispatchOnBackProgressed(event)
        fun cancel() = dispatchOnBackCancelled()
        fun complete() = dispatchOnBackCompleted()
    }
    val input: NavigationEventInput get() = forwardingInput

    override fun onBackStarted(event: NavigationEvent) {
        forwardingProgress = predictiveEnabled()
        if (forwardingProgress) forwardingInput.start(event)
    }
    override fun onBackProgressed(event: NavigationEvent) {
        if (forwardingProgress) forwardingInput.progress(event)
    }
    override fun onBackCancelled() {
        if (forwardingProgress) forwardingInput.cancel()
        forwardingProgress = false
    }
    override fun onBackCompleted() {
        forwardingInput.complete()
        forwardingProgress = false
    }
}

@Composable
internal fun AppearanceNavigation(parent: NavigationEventDispatcher, fallback: Boolean = false, content: @Composable () -> Unit) {
    // An independent dispatcher is necessary: a child dispatcher shares its parent's processor
    // and would receive unfiltered system progress before the relay can inspect it.
    val owner = remember(parent, fallback) { object : NavigationEventDispatcherOwner {
        override val navigationEventDispatcher = if (fallback) NavigationEventDispatcher() else parent
    } }
    if (fallback) {
        val relay = remember(owner) { AppearanceBackRelay { false } }
        DisposableEffect(parent, owner, relay) {
            parent.addHandler(relay)
            owner.navigationEventDispatcher.addInput(relay.input)
            onDispose {
                relay.remove()
                owner.navigationEventDispatcher.removeInput(relay.input)
                owner.navigationEventDispatcher.dispose()
            }
        }
    }
    CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner, content = content)
}
