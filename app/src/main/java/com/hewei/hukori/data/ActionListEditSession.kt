package com.hewei.hukori.data

import com.hewei.hukori.model.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable
data class ActionListEnvelope(val parentKey: String, val initial: RuleDefinition)

/** Ordinary node editors work in this private command draft. Only confirm applies it. */
class ActionListEditSession internal constructor(
    val child: CommandEditSession,
    private val parent: CommandEditSession,
    private val initial: RuleDefinition,
    private val retire: () -> Unit,
) {
    val key get() = child.key
    val modified get() = child.working.value.actions.map(ScriptNode::canonical) != initial.actions.map(ScriptNode::canonical) ||
        child.working.value.editor.collections["ACTION"].orEmpty().trim() != initial.editor.collections["ACTION"].orEmpty().trim()
    var closed = false
        private set
    private var applied = false
    private val lock = Mutex()

    suspend fun restoreRecovery() {
        if (parent.recovery.value != null) parent.restoreRecovery()
        else if (parent.working.value == parent.baseline) parent.update(initial)
        child.restoreRecovery()
    }

    suspend fun confirm() = lock.withLock {
        check(!closed && !parent.closed) { "编辑会话已结束" }
        check(child.recovery.value == null && parent.recovery.value == null) { "请先处理恢复副本" }
        if (!applied) {
            val value = child.working.value
            require(value.actions.size <= 512) { "动作过多" }
            require(value.actions.map { it.id }.distinct().size == value.actions.size) { "动作标识重复" }
            parent.transform { current ->
                check(current.actions == initial.actions &&
                    current.editor.collections["ACTION"].orEmpty() == initial.editor.collections["ACTION"].orEmpty()) {
                    "动作已在其他位置修改，本次内容仍保留"
                }
                val actionTitle = value.editor.collections["ACTION"].orEmpty()
                val nextCollections = if (actionTitle.isBlank()) current.editor.collections - "ACTION"
                else current.editor.collections + ("ACTION" to actionTitle)
                current.copy(actions = value.actions, editor = current.editor.copy(collections = nextCollections))
            }
            // A cleanup failure may be retried without repeating the parent CAS or insertion.
            applied = true
        }
        close()
    }

    suspend fun discard() = lock.withLock { if (!closed) close() }
    private suspend fun close() {
        child.discard()
        closed = true
        retire()
    }
}
