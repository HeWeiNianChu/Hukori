package com.hewei.hukori.model

/** Runtime protocol introduced by the complete content/input/command capability batch. */
object ContentCommandCapabilities {
    const val MIN_RUNTIME_VERSION = 60
    val providers: Set<String> get() = TextCapabilities.providers + CommandControls.providers +
        ScreenTimeControls.providers + QuickSettingsTiles.providers + InputActions.editors + ShareContent.ID
}
