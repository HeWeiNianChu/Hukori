package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

interface NotificationHidePersistence {
    fun load(user: Int): List<NotificationHideRule>
    /** Replace one user's rules in one durable transaction. */
    fun replace(user: Int, rules: List<NotificationHideRule>)
}

data class NotificationHideDecision(val hidden: Boolean = false, val silent: Boolean = false)

/** Immutable publication; no I/O, controller calls or system objects on the callback path. */
class NotificationHideSnapshot(val rules: List<NotificationHideRule> = emptyList()) {
    val needsTitle = rules.any { !it.filters["title"].isNullOrBlank() }
    val needsText = rules.any { !it.filters["text"].isNullOrBlank() }
    private val compiled = rules.map { it to NotificationHideMatcher(it.filters) }
    fun matching(data: HiddenNotificationData, retained: List<NotificationHideRule> = emptyList()): List<NotificationHideRule> {
        val budget = NotificationMatchBudget()
        return compiled.filter { (rule, matcher) -> rule.user == data.user && rule !in retained && matcher.matches(data, budget) }.map { it.first }
    }
    fun decide(data: HiddenNotificationData): NotificationHideDecision {
        val budget = NotificationMatchBudget()
        var hidden = false
        var silent = false
        for ((rule, matcher) in compiled) if (rule.user == data.user && matcher.matches(data, budget)) {
            hidden = true
            silent = silent || rule.silence
            if (silent) break
        }
        return NotificationHideDecision(hidden, silent)
    }
}

/** Mutations are serialized by the hiding lane; callbacks only read the published snapshot. */
class NotificationHidingRuntime(private val persistence: NotificationHidePersistence, private val bootId: String) {
    @Volatile var snapshot = NotificationHideSnapshot(); private set
    private val loaded = HashSet<Int>()
    private val failures = HashMap<Int, String>()
    fun load(user: Int) {
        if (user in loaded) return
        val original = persistence.load(user)
        require(original.size <= NotificationHiding.MAX_RULES && original.all { it.user == user }) { "隐藏规则存储无效" }
        require(original.sumOf { r -> r.filters.values.sumOf(String::length) } <= 131072) { "隐藏规则总匹配配置超过上限" }
        require(original.map { it.id }.distinct().size == original.size) { "隐藏标识重复" }
        val retained = original.filter { it.persistent || it.bootId == bootId }
        retained.forEach(::validate)
        val next = NotificationHideSnapshot(snapshot.rules.filterNot { it.user == user } + retained)
        if (retained != original) persistence.replace(user, retained)
        snapshot = next; loaded += user
    }
    fun list(user: Int, ready: Boolean): NotificationHideListing {
        load(user)
        return NotificationHideListing(snapshot.rules.filter { it.user == user }, ready, failures[user])
    }
    fun update(user: Int, plan: SystemControlPlan, token: RunToken, prepare: () -> Unit,
        reconcile: (NotificationHideSnapshot, NotificationHideSnapshot) -> Unit): Map<String, Any> {
        load(user); token.check()
        val before = snapshot
        val current = before.rules.filter { it.user == user }
        val id = plan.text("hideId").ifBlank { if (token.commandOwner.isBlank()) "node:${plan.nodeId}" else "${token.commandOwner}:${plan.nodeId}" }
        val nextRules = when (plan.provider) {
            NotificationHiding.HIDE -> {
                val values = plan.values.filterKeys { it in NotificationHiding.filterKeys || it.endsWith("Mode") || it.endsWith("Combination") }
                val rule = NotificationHideRule(id, user, plan.nodeId, plan.text("persistent") == "true", bootId, values, plan.text("alerting") == "SILENCE", java.util.UUID.randomUUID().toString(), token.commandOwner)
                validate(rule)
                current.filterNot { it.id == id } + rule
            }
            NotificationHiding.RESTORE -> if (plan.text("restoreScope") == "ALL") emptyList() else current.filterNot { it.id == id }
            else -> error("未知隐藏操作")
        }
        require(nextRules.size <= NotificationHiding.MAX_RULES) { "隐藏规则最多 ${NotificationHiding.MAX_RULES} 条，请先恢复不再使用的规则" }
        require(nextRules.sumOf { r -> r.filters.values.sumOf(String::length) } <= 131072) { "隐藏规则总匹配配置超过上限" }
        val next = NotificationHideSnapshot(before.rules.filterNot { it.user == user } + nextRules)
        prepare(); token.check()
        persistence.replace(user, nextRules)
        // From here the durable rule change is committed. Cancellation cannot undo it silently.
        snapshot = next
        val failure = runCatching { reconcile(before, next) }.exceptionOrNull()
        if (failure != null) failures[user] = "规则已保存，显示同步尚未确认：${failure.message?.take(256)}" else failures.remove(user)
        return linkedMapOf<String, Any>("status" to if (failure == null) "SUBMITTED" else "UNKNOWN",
            "hideId" to id, "persistent" to (plan.text("persistent") == "true"),
            "removedRules" to (current.size - nextRules.size).coerceAtLeast(0)).apply { failures[user]?.let { put("detail", it) } }
    }
    fun reconcile(user: Int, work: (NotificationHideSnapshot) -> Unit) {
        load(user)
        try { work(snapshot); failures.remove(user) } catch (t: Throwable) { failures[user] = t.message?.take(256) ?: "隐藏通知同步失败"; throw t }
    }
    fun unloadOtherUsers(user: Int) {
        snapshot = NotificationHideSnapshot(snapshot.rules.filter { it.user == user })
        loaded.retainAll(setOf(user)); failures.keys.retainAll(setOf(user))
    }
    private fun validate(rule: NotificationHideRule) {
        require(rule.id.isNotBlank() && rule.id.length <= 256 && rule.user >= 0 && rule.bootId.isNotBlank() && rule.revision.length <= 64 && rule.commandId.length <= 128) { "隐藏规则身份无效" }
        val configuration = rule.filters.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) } + mapOf(
            "hideId" to kotlinx.serialization.json.JsonPrimitive(rule.id), "persistent" to kotlinx.serialization.json.JsonPrimitive(rule.persistent),
            "alerting" to kotlinx.serialization.json.JsonPrimitive(if (rule.silence) "SILENCE" else "KEEP"))
        NotificationHiding.parse(ScriptNode(id = rule.nodeId, provider = NotificationHiding.HIDE, configuration = configuration), false)
    }
}

/** A matched active notification stays hidden until its rule is removed/replaced or NMS cancels it. */
class NotificationHideLedger(private val capacity: Int = 2048) {
    private val matched = LinkedHashMap<Pair<Int, String>, List<NotificationHideRule>>()
    @Synchronized fun decide(data: HiddenNotificationData, snapshot: NotificationHideSnapshot): NotificationHideDecision {
        val key = data.user to data.key
        val retained = matched[key].orEmpty().filter { it in snapshot.rules }
        val current = snapshot.matching(data, retained)
        val next = (retained + current).distinctBy { it.id }
        if (next.isEmpty()) matched.remove(key) else {
            require(key in matched || matched.size < capacity) { "隐藏通知索引达到上限" }
            matched[key] = next
        }
        return NotificationHideDecision(next.isNotEmpty(), next.any { it.silence })
    }
    @Synchronized fun retained(user: Int, key: String, snapshot: NotificationHideSnapshot): NotificationHideDecision {
        val active = matched[user to key].orEmpty().filter { it in snapshot.rules }
        return NotificationHideDecision(active.isNotEmpty(), active.any { it.silence })
    }
    @Synchronized fun wasHidden(data: HiddenNotificationData) = matched[data.user to data.key]?.isNotEmpty() == true
    @Synchronized fun remove(key: String) { matched.keys.removeAll { it.second == key } }
    @Synchronized fun clear() = matched.clear()
    @get:Synchronized val size get() = matched.size
}
