package com.hewei.hukori.hook

/** Values from each screenshot app's own request contract, not Android SDK numbers. */
internal object VendorScreenshotKinds {
    fun hyper(type: Int): String? = when (type) {
        1, 4, 6, 99 -> "FULL"
        3, 5, 98, 100 -> "REGION"
        else -> null
    }
}
