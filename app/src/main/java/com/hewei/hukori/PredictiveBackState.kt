package com.hewei.hukori

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PredictiveBackMode(val enabled: Boolean, val platformManaged: Boolean)

/** Only committed preferences enter this controller; UI drafts must never recreate a window. */
internal class PredictiveBackState(
    private val supported: Boolean,
    initialEnabled: Boolean,
    private val saveStartupValue: (Boolean) -> Unit,
    private val setPlatformEnabled: (Boolean) -> Boolean,
) {
    private var cachedEnabled = initialEnabled
    private var failureReported = false
    private val mutableMode = MutableStateFlow(
        PredictiveBackMode(initialEnabled, supported && setPlatformEnabled(initialEnabled)),
    )
    val mode = mutableMode.asStateFlow()

    fun applySaved(enabled: Boolean) {
        if (cachedEnabled != enabled) {
            saveStartupValue(enabled)
            cachedEnabled = enabled
        }
        val current = mode.value
        if (!current.platformManaged || current.enabled == enabled) return
        mutableMode.value = if (setPlatformEnabled(enabled)) PredictiveBackMode(enabled, true)
            else current.copy(platformManaged = false)
    }

    fun takeFailureNotice(): Boolean {
        if (!supported || mode.value.platformManaged || failureReported) return false
        failureReported = true
        return true
    }
}

