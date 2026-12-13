package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class VendorScreenshotKindsTest {
    @Test fun hyperOwnTypesIncludeRearNoAnimationAndStylusButNotAospRegionValue() {
        listOf(1, 4, 6, 99).forEach { assertEquals("FULL", VendorScreenshotKinds.hyper(it)) }
        listOf(3, 5, 98, 100).forEach { assertEquals("REGION", VendorScreenshotKinds.hyper(it)) }
        listOf(-1, 0, 2, 7, 101).forEach { assertNull(VendorScreenshotKinds.hyper(it)) }
    }
}
