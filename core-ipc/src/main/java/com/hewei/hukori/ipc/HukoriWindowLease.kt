package com.hewei.hukori.ipc

import android.content.Context
import com.hewei.hukori.model.RuntimeWindowQuery
import com.hewei.hukori.model.RuntimeWindowState

/** Local platform ownership contract shared by the dialog and screenshot renderers. */
interface HukoriWindowLease : AutoCloseable {
    val context: Context
    val resources: Context
}

fun interface HukoriWindowFactory {
    fun acquire(userId: Int, displayId: Int, type: Int): HukoriWindowLease
    fun state(query: RuntimeWindowQuery, applicationAllowed: Boolean = false): RuntimeWindowState =
        RuntimeWindowState(query = query, displayId = query.displayId, error = "窗口策略不可用")
    fun requireType(type: Int, query: RuntimeWindowQuery) {
        val state = state(query)
        val level = state.levels.firstOrNull { it.type == type }
        check(level?.available == true) { level?.reason ?: state.error.ifBlank { "窗口类型不可用" } }
    }
}
