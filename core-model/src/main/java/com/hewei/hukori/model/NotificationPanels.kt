package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

object NotificationPanels {
    const val MIN_RUNTIME_VERSION = 47
    const val SHADE_OPEN = "system.panel.notification.open"
    const val SHADE_CLOSE = "system.panel.notification.close"
    const val QS_OPEN = "system.panel.quickSettings.open"
    const val QS_CLOSE = "system.panel.quickSettings.close"
    const val SHADE_OPENED = "system.panel.notification.opened.match"
    const val SHADE_CLOSED = "system.panel.notification.closed.match"
    const val QS_OPENED = "system.panel.quickSettings.opened.match"
    const val QS_CLOSED = "system.panel.quickSettings.closed.match"
    val actions = setOf(SHADE_OPEN, SHADE_CLOSE, QS_OPEN, QS_CLOSE)
    val conditions = setOf(SHADE_OPENED, SHADE_CLOSED, QS_OPENED, QS_CLOSED)
    val providers = actions + conditions
    fun quickSettings(id: String) = id in setOf(QS_OPEN, QS_CLOSE, QS_OPENED, QS_CLOSED)
    fun opened(id: String) = id in setOf(SHADE_OPEN, QS_OPEN, SHADE_OPENED, QS_OPENED)
    val definitions by lazy {
        listOf(SHADE_OPEN to "打开通知栏", SHADE_CLOSE to "收起通知栏", QS_OPEN to "打开快捷面板", QS_CLOSE to "收起快捷面板",
            SHADE_OPENED to "通知栏已打开", SHADE_CLOSED to "通知栏已收起", QS_OPENED to "快捷面板已打开", QS_CLOSED to "快捷面板已收起").map { (id, name) ->
            CapabilityDefinition(id = "builtin.$id", name = name, kind = if (id in conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION,
                category = "通知面板", keywords = listOf(name, "通知栏", "快捷设置", "控制中心"),
                description = if (id == QS_CLOSE) "合并面板退回通知栏，独立控制中心只关闭快捷面板；无法单独收起的布局保持原状并报告原因。"
                    else "以面板的实际可见展开状态判断；紧凑快捷开关行不算快捷面板打开，状态未知时报告不可用。",
                script = ScriptNode(provider = id), createdAt = 0,
                outputs = if (id in conditions) "result：Boolean；状态未知时报告不可用" else "result：Map，status（CONFIRMED / SUBMITTED）、notificationOpen、quickSettingsOpen")
        }
    }
    fun parse(node: ScriptNode): SystemControlPlan {
        require(node.configuration.isEmpty() && node.boundParameters.isEmpty()) { "面板能力没有配置参数" }
        return SystemControlPlan(node.provider, node.id, emptyMap())
    }
}

/** Null is unobservable, not closed. One reply captures both states on the UI thread. */
@Serializable data class NotificationPanelState(
    val user: Int, val session: Long, val sequence: Long,
    val notificationOpen: Boolean? = null, val quickSettingsOpen: Boolean? = null,
    val layout: String = "UNKNOWN", val failure: String? = null,
) {
    fun value(provider: String): Boolean? = if (NotificationPanels.quickSettings(provider)) quickSettingsOpen else notificationOpen
}
@Serializable data class NotificationPanelReply(val status: String, val state: NotificationPanelState)
