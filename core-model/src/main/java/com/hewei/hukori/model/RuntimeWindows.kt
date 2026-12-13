package com.hewei.hukori.model

import kotlinx.serialization.Serializable

@Serializable enum class RuntimeWindowPurpose { DIALOG, INPUT_PICKER, SCREENSHOT_SELECTION, SCREENSHOT_FEEDBACK, SCREEN_COPY, SCREEN_DRAWBOARD }
@Serializable data class RuntimeWindowQuery(
    val purpose: RuntimeWindowPurpose = RuntimeWindowPurpose.DIALOG,
    val displayId: Int = 0,
    val application: Boolean = false,
    val capture: DialogCapture = DialogCapture.NONE,
)
@Serializable data class RuntimeWindowState(
    val version: Int = 1,
    val host: String = "system_server",
    val displayId: Int = 0,
    val levels: List<DialogWindowLevel> = emptyList(),
    val surfaceCaptureAvailable: Boolean = false,
    val error: String = "",
    val query: RuntimeWindowQuery = RuntimeWindowQuery(),
    val imeLayer: Int? = null,
    val stackingNote: String = "层级来自当前窗口策略；同层窗口顺序、焦点、锁屏和厂商策略仍会影响实际显示。",
)

/** Token ownership is independent of UID; reserved system windows are not general overlays. */
object RuntimeWindows {
    const val MIN_RUNTIME_VERSION = 35
    val interactiveTypes = setOf(2002, 2003, 2007, 2008, 2009, 2010, 2020, 2038)
    fun unavailable(type: Int, application: Boolean): String = when {
        application && type != 2038 -> "普通应用仅支持应用悬浮窗（2038）"
        type < 2000 -> "需要所属 Activity 的窗口 token"
        type == 2035 -> "需要无障碍服务专属 token"
        type in setOf(2006, 2015, 2005) -> "系统强制为不可交互窗口"
        type !in interactiveTypes -> "系统专用窗口或需要专用 token"
        else -> ""
    }
    fun unavailable(type: Int, query: RuntimeWindowQuery): String {
        val base = unavailable(type, query.application)
        if (base.isNotEmpty()) return base
        return when {
            query.application && query.purpose !in setOf(RuntimeWindowPurpose.SCREENSHOT_SELECTION, RuntimeWindowPurpose.SCREEN_COPY, RuntimeWindowPurpose.SCREEN_DRAWBOARD) -> "应用宿主仅用于截图框选或屏幕工具"
            query.purpose == RuntimeWindowPurpose.INPUT_PICKER && type != 2038 -> "屏幕拾取固定使用应用悬浮层（2038）"
            query.purpose in setOf(RuntimeWindowPurpose.SCREENSHOT_SELECTION, RuntimeWindowPurpose.SCREENSHOT_FEEDBACK) && type !in ScreenshotAction.windowTypes -> "截图配置不支持此窗口类型"
            query.capture != DialogCapture.NONE && query.purpose != RuntimeWindowPurpose.DIALOG -> "此用途没有对话框截图隐藏设置"
            else -> ""
        }
    }
}
