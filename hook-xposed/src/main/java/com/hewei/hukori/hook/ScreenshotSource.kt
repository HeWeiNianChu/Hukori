package com.hewei.hukori.hook

/** Plan requirements are independent: missing save machinery cannot disable REQUESTED. */
internal data class ScreenshotRequirements(val requested: Boolean = false, val saved: Boolean = false) {
    val enabled get() = requested || saved
}
internal interface ScreenshotSource : AutoCloseable {
    fun update(needs: ScreenshotRequirements, user: Int, revision: Long)
}
