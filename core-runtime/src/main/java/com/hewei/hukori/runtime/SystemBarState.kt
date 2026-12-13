package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** A real source snapshot, never populated from a requested mode. Null means unobservable. */
data class SystemBarObservation(val visible: Boolean?, val reserved: Boolean?, val failure: String? = null) {
    fun matches(mode: SystemBarMode): Boolean {
        if (failure != null || visible == null || mode == SystemBarMode.HIDE && reserved == null)
            throw CapabilityUnavailable(failure ?: "系统栏实际状态尚不可用")
        return when (mode) {
            SystemBarMode.SHOW -> visible
            SystemBarMode.HIDE -> !visible && reserved == false
        }
    }
}

data class SystemBarScenes(val keyboard: Boolean = false, val lockscreen: Boolean = false,
    val notifications: Boolean = false)

/** The caller serializes this value with its display's window policy, not with an engine node. */
data class SystemBarRequest(val mode: SystemBarMode, val spec: SystemBarSpec) {
    fun effective(scenes: SystemBarScenes): SystemBarMode? = when (mode) {
        SystemBarMode.SHOW -> SystemBarMode.SHOW
        SystemBarMode.HIDE -> SystemBarMode.HIDE.takeIf {
            spec.keepsHidden(scenes.keyboard, scenes.lockscreen, scenes.notifications)
        }
    }
}
