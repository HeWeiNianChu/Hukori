package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Immutable preparation output. No per-occurrence union, regex compilation or subscription scan. */
data class BroadcastRoutingPlan(
    val receiverRows: List<ReceiverRow> = emptyList(),
    val receiverByAction: Map<String, List<ReceiverRow>> = emptyMap(),
    val highExtras: Map<String, Set<String>> = emptyMap(),
    val wildcardExtras: Set<String>? = null,
    val problems: Map<String, String> = emptyMap(),
) {
    data class Filter(val schemes: Set<String>, val categories: Set<String>)
    data class ReceiverRow(val key: String, val actions: Set<String>, val filter: Filter,
        val extras: Set<String>, val needsSender: Boolean)
    val filters: Map<Filter, Set<String>> = receiverRows.groupBy { it.filter }
        .mapValues { (_, rows) -> rows.flatMap { it.actions }.toSet() }
    val needsHighSource: Boolean get() = highExtras.isNotEmpty() || wildcardExtras != null
    fun highKeys(action: String): Set<String>? = highExtras[action] ?: wildcardExtras

    companion object {
        fun prepare(rows: List<TriggerRouter.Subscription>): BroadcastRoutingPlan {
            val receivers = ArrayList<ReceiverRow>()
            val exact = HashMap<String, MutableSet<String>>()
            var wildcard: MutableSet<String>? = null
            val problems = LinkedHashMap<String, String>()
            rows.filter { it.trigger.spec.provider == Providers.BROADCAST }.forEach { row ->
                val spec = row.trigger.spec
                val key = "${row.rule.id}:${row.trigger.id}"
                val action = requireNotNull(row.broadcastAction)
                val actions = BroadcastTriggers.exactActions(action)
                if (spec.broadcast.mode == BroadcastMode.RECEIVER) {
                    try {
                        BroadcastTriggers.validate(spec)
                        require(!actions.isNullOrEmpty() && actions.all { it.length <= 256 }) { "普通接收的 Action 参数尚未解析为非空固定列表" }
                        receivers += ReceiverRow(key, actions, Filter(spec.broadcast.schemes, spec.broadcast.categories),
                            spec.broadcast.extras.keys.toSet(), BroadcastTriggers.needsSender(spec))
                    } catch (failure: IllegalArgumentException) {
                        problems[key] = failure.message ?: "普通接收配置不可用"
                    }
                } else if (actions == null) {
                    val keys = wildcard ?: HashSet<String>().also { wildcard = it }
                    keys.addAll(spec.broadcast.extras.keys)
                } else actions.forEach { value -> exact.getOrPut(value) { HashSet() }.addAll(spec.broadcast.extras.keys) }
            }
            val wild = wildcard?.toSet()
            return BroadcastRoutingPlan(receivers.toList(), receivers.flatMap { row -> row.actions.map { it to row } }
                .groupBy({ it.first }, { it.second }), exact.mapValues { (_, keys) -> keys + wild.orEmpty() }, wild, problems)
        }
    }
}
