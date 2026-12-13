package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*

/** Provider whitelist shared by native peer plan selection and receive-side payload validation. */
object SystemUiNativeEvents {
    val providers = setOf(Providers.AUTHENTICATION, ScreenshotTriggers.ID)
    fun validPayload(event: TriggerEvent): Boolean = when (event.provider) {
        ScreenshotTriggers.ID -> ScreenshotTriggers.validEvent(event)
        Providers.AUTHENTICATION -> event.id.length in 1..128 && event.values.size <= 8 && event.triggerIds.isEmpty() && !event.truncated &&
            (event.values["result"] as? JsonPrimitive)?.content in setOf("SUCCESS", "FAILURE") &&
            (event.values["method"] as? JsonPrimitive)?.content in setOf("PASSWORD", "PIN", "PATTERN")
        else -> false
    }
}
