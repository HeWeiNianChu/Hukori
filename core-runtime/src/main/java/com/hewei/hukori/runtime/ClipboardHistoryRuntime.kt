package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Null means complete disk bodies/index coverage are required, never a negative condition. */
object ClipboardHistoryRuntime {
    fun requiresRegex(plan: SystemControlPlan) =
        (plan.provider != GlobalClipboardCapabilities.ITEM_MATCH ||
            (plan.values["expectation"] ?: "MATCH_FIELDS") == "MATCH_FIELDS") &&
        plan.values["textMode"]?.startsWith("REGEX") == true &&
        plan.values["text"].orEmpty().lines().any(String::isNotBlank)

    fun scope(plan: SystemControlPlan) = GlobalClipboardScope.valueOf(plan.values["scope"] ?: "DEFAULT")
    fun query(plan: SystemControlPlan, now: Long, applicationPackages: Set<String> = emptySet()): GlobalClipboardQuery {
        val age = (plan.values["age"]?.toLongOrNull() ?: 0L) * when (plan.values["timeUnit"]) {
            "HOURS" -> 3_600_000L
            "SECONDS" -> 1_000L
            else -> 60_000L
        }
        val boundary = (now - age).coerceAtLeast(0)
        val kind = plan.values["kind"] ?: "ANY"
        return GlobalClipboardQuery(text = plan.values["text"].orEmpty(), scope = scope(plan),
            kinds = if (kind == "ANY") emptySet() else setOf(GlobalClipboardEntryKind.valueOf(kind)),
            sourcePackages = applicationPackages + plan.values["packages"].orEmpty().lines().map(String::trim).filter(String::isNotEmpty),
            sourceField = GlobalClipboardSourceField.valueOf(plan.values["matchField"] ?: "EITHER"),
            updatedAfter = boundary.takeIf { plan.values["time"] == "RECENT" },
            updatedBefore = boundary.takeIf { plan.values["time"] == "OLDER" })
    }

    fun matcher(plan: SystemControlPlan, now: Long, packages: Set<String> = emptySet()) = GlobalClipboardMatcher(query(plan, now, packages),
        TextMatchMode.valueOf(plan.values["textMode"] ?: "CONTAINS"), MatchCombination.valueOf(plan.values["textCombination"] ?: "ANY"),
        when (plan.values["pinned"]) { "ON" -> true; "OFF" -> false; else -> null })

    fun locate(plan: SystemControlPlan, history: GlobalClipboardHistory): GlobalClipboardEntry? = when (
        plan.values[if (plan.provider == GlobalClipboardCapabilities.READ) "mode" else "target"] ?: "BY_INDEX") {
        "BY_ID" -> history.get(plan.text("entryId"))
        "LATEST" -> history.at(1, GlobalClipboardScope.CHRONO)
        else -> history.at(plan.values["index"]?.toInt() ?: 1, scope(plan))
    }

    fun readResult(rows: List<GlobalClipboardEntry>, totalCount: Int, pinnedCount: Int): Map<String, Any?> {
        val first = rows.firstOrNull()?.asMap()
        val output = first.orEmpty() + mapOf("found" to rows.isNotEmpty(), "entry" to first,
            "items" to rows.map { it.asMap() }, "count" to rows.size, "totalCount" to totalCount, "pinnedCount" to pinnedCount)
        // Account for JSON escaping and the first entry repeated in the documented output fields.
        val bytes = DictionaryValues.json(DictionaryValues.encode(output)).toString().toByteArray(Charsets.UTF_8).size
        require(bytes <= GlobalClipboardLimits.RESULT_BYTES) { "搜索结果超过输出上限，请缩小数量或按 ID 读取" }
        return output
    }

    fun compare(actual: Int, plan: SystemControlPlan): Boolean {
        val expected = plan.values["count"]?.toInt() ?: 1
        return when (plan.values["compare"]) {
            "EQ" -> actual == expected; "NE" -> actual != expected; "GT" -> actual > expected
            "LE" -> actual <= expected; "LT" -> actual < expected; else -> actual >= expected
        }
    }

    private fun contains(count: Int, plan: SystemControlPlan) = when (plan.values["expectation"]) {
        "NONE" -> count == 0
        "AT_LEAST_N" -> count >= (plan.values["count"]?.toInt() ?: 1)
        else -> count > 0
    }

    fun fast(plan: SystemControlPlan, snapshot: GlobalClipboardSnapshot, now: Long): Boolean? {
        if (requiresRegex(plan)) return null
        // Application sets are resolved outside the fast path; dynamic sets may have changed.
        if (!plan.values["applicationSetIds"].isNullOrBlank()) return null
        val scope = scope(plan)
        if (plan.provider == GlobalClipboardCapabilities.COUNT_MATCH && plan.values["packages"].isNullOrBlank() &&
            (plan.values["time"] ?: "ANY") == "ANY") return compare(snapshot.count(scope), plan)
        if (plan.provider in setOf(GlobalClipboardCapabilities.ITEM_MATCH, GlobalClipboardCapabilities.SOURCE_MATCH)) {
            val latest = plan.values["target"] == "LATEST"
            val selectedScope = if (latest) GlobalClipboardScope.CHRONO else scope
            val index = if (latest) 1 else plan.values["index"]?.toInt() ?: 1
            if (!snapshot.coversIndex(index, selectedScope)) return null
            val row = snapshot.at(index, selectedScope)
            if (plan.values["expectation"] == "NOT_EXISTS") return row == null
            if (plan.values["expectation"] == "EXISTS") return row != null
            if (row == null) return false
            val matcher = matcher(plan, now)
            if (matcher.needsText && row.text.length != row.charCount) return null
            return matcher.matches(row)
        }
        val recent = plan.values["recentCount"]?.toInt() ?: 0
        val limit = if (recent > 0) minOf(recent, snapshot.count(scope)) else snapshot.count(scope)
        if (!snapshot.coversPrefix(scope, limit)) return null
        val matcher = matcher(plan, now)
        val rows = snapshot.entries(scope).take(limit).filter(matcher::metadataMatches)
        if (matcher.needsText && rows.any { it.text.length != it.charCount }) return null
        val count = rows.count(matcher::matches)
        return if (plan.provider == GlobalClipboardCapabilities.COUNT_MATCH) compare(count, plan) else contains(count, plan)
    }

    fun matches(plan: SystemControlPlan, history: GlobalClipboardHistory, now: Long, packages: Set<String>): Boolean {
        if (plan.provider in setOf(GlobalClipboardCapabilities.ITEM_MATCH, GlobalClipboardCapabilities.SOURCE_MATCH)) {
            val row = locate(plan, history)
            return when (plan.values["expectation"]) {
                "NOT_EXISTS" -> row == null
                "EXISTS" -> row != null
                else -> row != null && matcher(plan, now, packages).matches(row)
            }
        }
        val count = history.search(matcher(plan, now, packages), scope(plan), plan.values["recentCount"]?.toInt() ?: 0).count()
        return if (plan.provider == GlobalClipboardCapabilities.COUNT_MATCH) compare(count, plan) else contains(count, plan)
    }
}
