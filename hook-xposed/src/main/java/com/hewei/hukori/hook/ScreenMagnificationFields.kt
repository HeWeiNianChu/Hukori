package com.hewei.hukori.hook

/** Exact ROM-verified fields, resolved once; no reflection search or borrowed object retention per read. */
internal class ScreenMagnificationFields(private val type: Class<*>) {
    private fun field(name: String) = type.getDeclaredField(name).apply {
        check(this.type == java.lang.Float.TYPE) { "screen_magnification：$name 类型不符" }
        isAccessible = true
    }
    private val scale = field("scale")
    private val offsetX = field("offsetX")
    private val offsetY = field("offsetY")

    fun snapshot(value: Any?) = value?.let {
        ScreenMagnification(scale.getFloat(it), offsetX.getFloat(it), offsetY.getFloat(it))
    }
}
