package com.hewei.hukori.hook

import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.model.InputNodeReference
import com.hewei.hukori.model.ScreenNode
import com.hewei.hukori.runtime.InputActionFailure

/** Uses the existing system interaction connection, including virtual nodes without an app peer. */
internal class SystemNodeTextEditRoute private constructor(
    private val target: InputNodeReference,
    private val operation: String,
    private val action: Int,
) {
    fun execute(refresh: () -> ScreenNode, live: () -> Unit,
                dispatch: (Int, Map<String, Any>) -> Boolean): Boolean {
        live()
        val current = refresh()
        requireCurrent(target, current, operation)
        check(current.actions.containsKey(action.toString())) { "目标已不再支持此文本编辑操作；尚未提交" }
        live()
        // A false callback or exception can follow a side effect. The caller must never replay it.
        if (!dispatch(action, emptyMap()))
            throw InputActionFailure("UNKNOWN", 0, "节点未确认文本编辑结果，可能已经执行；未重试")
        return true
    }

    companion object {
        fun prepare(target: InputNodeReference, node: ScreenNode, operation: String): SystemNodeTextEditRoute? {
            if (target.source != "SYSTEM_NODE" || node.source != "SYSTEM_NODE") return null
            val action = when (operation) {
                "COPY" -> AccessibilityNodeInfo.ACTION_COPY
                "CUT" -> AccessibilityNodeInfo.ACTION_CUT
                "PASTE" -> AccessibilityNodeInfo.ACTION_PASTE
                else -> return null
            }
            requireCurrent(target, node, operation)
            return if (node.actions.containsKey(action.toString())) SystemNodeTextEditRoute(target, operation, action) else null
        }

        private fun requireCurrent(target: InputNodeReference, node: ScreenNode, operation: String) {
            check(node.source == "SYSTEM_NODE" && node.id == target.nodeId && node.windowId == target.windowId &&
                node.windowGeneration == target.windowGeneration && node.packageName == target.packageName) {
                "文本编辑节点或窗口已改变；尚未提交"
            }
            check(node.visible && node.enabled && node.editable && node.focused) { "文本编辑目标已失效；尚未提交" }
            require(!node.password || operation !in setOf("COPY", "CUT")) { "密码输入框不支持复制或剪切" }
        }
    }
}
