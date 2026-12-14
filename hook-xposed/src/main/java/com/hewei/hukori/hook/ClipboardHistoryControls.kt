package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.model.GlobalClipboardCapabilities as C
import com.hewei.hukori.runtime.*
import java.util.concurrent.CompletableFuture

/** Prepared bindings borrow the module service; closing a node never closes the user's history. */
internal class ClipboardHistoryControls(
    private val selected: Int,
    private val user: () -> Int,
    private val service: SystemClipboardHistoryService,
    private val packages: (Collection<String>, Int, Int, () -> Unit) -> List<String>,
    private val apply: (GlobalClipboardEntry, Boolean, Boolean, RunToken) -> CompletableFuture<Any?>,
    private val panel: (SystemControlPlan, RunToken) -> Any?,
    private val regex: (SystemControlPlan, List<String>, RunToken) -> Set<Int>,
    private val syncCurrent: (GlobalClipboardEntry, RunToken) -> CompletableFuture<Any?>,
) : SystemControlBinding {
    override val valid get() = selected == user()
    override fun fastSample(plan: SystemControlPlan): Any? {
        check(valid)
        return service.snapshot(selected)?.let { ClipboardHistoryRuntime.fast(plan, it, System.currentTimeMillis()) }
    }
    override fun read(plan: SystemControlPlan, token: RunToken): Any {
        check(valid); token.check()
        val resolved = resolvePackages(plan, token)
        if (ClipboardHistoryRuntime.requiresRegex(plan)) {
            val found = regexSearch(plan, token, resolved, if (plan.provider == C.COUNT_MATCH) Int.MAX_VALUE else when (plan.values["expectation"]) {
                "AT_LEAST_N" -> plan.values["count"]?.toInt() ?: 1
                else -> 1
            })
            return when (plan.provider) {
                C.ITEM_MATCH, C.SOURCE_MATCH -> found.ids.isNotEmpty()
                C.COUNT_MATCH -> ClipboardHistoryRuntime.compare(found.ids.size, plan)
                else -> when (plan.values["expectation"]) {
                    "NONE" -> found.ids.isEmpty()
                    "AT_LEAST_N" -> found.ids.size >= (plan.values["count"]?.toInt() ?: 1)
                    else -> found.ids.isNotEmpty()
                }
            }
        }
        return service.submit(selected) { history ->
            token.check(); check(valid)
            ClipboardHistoryRuntime.matches(plan, history, System.currentTimeMillis(), resolved)
        }.get()
    }
    override fun matches(plan: SystemControlPlan, value: Any) = value as Boolean
    private fun resolvePackages(plan: SystemControlPlan, token: RunToken): Set<String> {
        val ids = plan.values["applicationSetIds"].orEmpty().lines().map(String::trim).filter(String::isNotEmpty)
        return if (ids.isEmpty()) emptySet() else packages(ids, selected, 256, token::check).toSet()
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any? {
        check(valid); token.check()
        if (plan.provider == C.PANEL) return panel(plan, token)
        if (plan.provider == C.ADD && plan.text("type") == "IMAGE") {
            val work = service.addImage(selected, plan.text("image"), plan.text("label"), plan.text("pinned") == "ON", "ACTION",
                when (plan.text("deduplicate")) { "ALWAYS_ADD" -> false; "DEDUPLICATE" -> true; else -> null })
                .thenCompose { added ->
                    val output = added.entry.asMap() + mapOf("deduplicated" to added.deduplicated, "totalCount" to added.totalCount)
                    if (plan.text("syncSystem") == "ON") apply(added.entry, false, false, token).thenApply { output as Any? }
                    else CompletableFuture.completedFuture(output as Any?)
                }
            return ControlPending(work) { token.cancelled = true }
        }
        val resolved = resolvePackages(plan, token)
        val isolated = if (ClipboardHistoryRuntime.requiresRegex(plan) &&
            (plan.provider == C.READ && plan.text("mode") == "SEARCH" || plan.provider == C.DELETE && plan.text("mode") == "MATCH"))
            regexSearch(plan, token, resolved, if (plan.provider == C.READ) plan.text("limit").toInt() else Int.MAX_VALUE) else null
        val result = service.submit(selected) { history ->
            check(valid); token.check()
            if (isolated != null) check(history.generation == isolated.generation) { "历史已变化，请重试" }
            fun locate() = ClipboardHistoryRuntime.locate(plan, history)
            fun deduplicate() = when (plan.values["deduplicate"]) {
                "ALWAYS_ADD" -> false; "DEDUPLICATE" -> true; else -> history.settings.automaticDeduplication
            }
            val now = System.currentTimeMillis()
            when (plan.provider) {
                C.ADD -> {
                    require(plan.text("type") != "IMAGE") { "clipboard_image_import_required" }
                    val text = plan.text("text")
                    val kind = if (text.startsWith("https://", true) || text.startsWith("http://", true)) GlobalClipboardEntryKind.LINK else GlobalClipboardEntryKind.TEXT
                    val added = history.add(GlobalClipboardEntry(seq = 0, kind = kind, text = text,
                        label = plan.text("label"), pinned = plan.text("pinned") == "ON", createdAt = now,
                        origin = "ACTION", mimeTypes = listOf("text/plain")), deduplicate())
                    Result(added.entry.asMap() + mapOf("deduplicated" to added.deduplicated, "totalCount" to history.size),
                        added.entry.takeIf { plan.text("syncSystem") == "ON" })
                }
                C.READ -> {
                    val candidates = if (isolated != null) isolated.ids.asSequence().map { requireNotNull(history.get(it)) }
                        else if (plan.text("mode") == "SEARCH") history.search(ClipboardHistoryRuntime.matcher(plan, now, resolved),
                            ClipboardHistoryRuntime.scope(plan)).take(plan.text("limit").toInt()).map { requireNotNull(history.get(it.id)) }
                        else sequenceOf(locate()).filterNotNull()
                    val rows = ArrayList<GlobalClipboardEntry>()
                    var output = ClipboardHistoryRuntime.readResult(rows, history.size, history.pinnedCount)
                    candidates.forEach { row ->
                        rows.add(row)
                        output = ClipboardHistoryRuntime.readResult(rows, history.size, history.pinnedCount)
                    }
                    Result(output)
                }
                C.EDIT -> {
                    val row = locate()?.let { history.edit(it.id, plan.text("newText"), now, deduplicate()) }
                    Result(row?.asMap().orEmpty() + ("updated" to (row != null)), row,
                        currentOnly = plan.text("syncSystem") != "ON")
                }
                C.PIN -> {
                    val row = locate()?.let { history.pin(it.id, when (plan.text("operation")) { "PIN" -> true; "UNPIN" -> false; else -> !it.pinned }, now) }
                    Result(row?.asMap().orEmpty() + ("updated" to (row != null)))
                }
                C.APPLY -> {
                    val row = locate() ?: error("clipboard_entry_missing")
                    Result(row.asMap() + ("applied" to true), row, plan.text("mode") == "PASTE", plan.text("restoreClipboard") == "ON")
                }
                C.DELETE -> {
                    val ids = when (plan.text("mode")) {
                        "CLEAR_ALL", "CLEAR_UNPINNED" -> history.rows().map { it.id }
                        "MATCH" -> isolated?.ids ?: history.search(ClipboardHistoryRuntime.matcher(plan, now, resolved), ClipboardHistoryRuntime.scope(plan)).map { it.id }.toList()
                        "BY_ID" -> listOf(plan.text("entryId"))
                        else -> listOfNotNull(history.at(plan.text("index").toInt(), ClipboardHistoryRuntime.scope(plan))?.id)
                    }
                    val protect = when (plan.text("mode")) { "CLEAR_ALL", "BY_ID" -> false; "CLEAR_UNPINNED" -> true; else -> plan.text("protectPinned") == "ON" }
                    val deleted = history.delete(ids, protect)
                    history.flush()
                    Result(mapOf("deletedCount" to deleted, "remainingCount" to history.size))
                }
                C.DEDUPLICATE -> Result(mapOf("removedCount" to history.deduplicate(plan.text("keepStrategy") == "KEEP_PINNED_FIRST"),
                    "remainingCount" to history.size))
                else -> error("clipboard_provider_unknown")
            }
        }.thenCompose { result ->
            if (result.apply == null) CompletableFuture.completedFuture(result.output as Any?)
            else (if (result.currentOnly) syncCurrent(result.apply, token)
                else apply(result.apply, result.paste, result.restore, token)).thenApply { result.output }
        }
        return ControlPending(result) { token.cancelled = true }
    }
    private data class RegexResult(val generation: Long, val ids: List<String>)
    private fun regexSearch(plan: SystemControlPlan, parent: RunToken, packages: Set<String>, limit: Int): RegexResult {
        val token = RunToken.forScope(parent.executionScope).apply {
            deadlineNanos = minOf(parent.deadlineNanos,
                System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3))
        }
        val cancellation = parent.onCancellation { token.cancelled = true }
        try {
            token.check()
            val metadataPlan = plan.copy(values = plan.values + ("text" to ""))
            val now = System.currentTimeMillis()
            val source = token.awaitCompletion(service.submit(selected) { history ->
                token.check(); check(valid)
                val matcher = ClipboardHistoryRuntime.matcher(metadataPlan, now, packages)
                val candidates = if (plan.provider in setOf(C.ITEM_MATCH, C.SOURCE_MATCH))
                    listOfNotNull(ClipboardHistoryRuntime.locate(plan, history)).filter(matcher::metadataMatches)
                else history.search(matcher, ClipboardHistoryRuntime.scope(plan),
                    plan.values["recentCount"]?.toInt() ?: 0).toList()
                history.generation to candidates.map { it.id }
            })
            val matches = ArrayList<String>()
            var offset = 0
            while (offset < source.second.size && matches.size < limit) {
                token.check(); check(valid)
                val rows = token.awaitCompletion(service.submit(selected) { history ->
                    token.check(); check(history.generation == source.first) { "历史已变化，请重试" }
                    var bytes = 0
                    val page = ArrayList<GlobalClipboardEntry>()
                    for (position in offset until minOf(offset + 50, source.second.size)) {
                        val row = requireNotNull(history.get(source.second[position]))
                        // JSON can escape every UTF-16 code unit to six ASCII bytes.
                        val cost = row.text.length * 6 + 256
                        if (page.isNotEmpty() && bytes + cost > 400 * 1024) break
                        require(cost <= 400 * 1024) { "完整文本超过正则批次预算" }
                        page.add(row)
                        bytes += cost
                    }
                    page
                })
                regex(plan, rows.map { it.text }, token).sorted().forEach { index ->
                    if (matches.size < limit) matches.add(rows[index].id)
                }
                offset += rows.size
            }
            // A capture or edit may have happened during the last isolated evaluation.
            // Conditions and actions must both reject a result from that stale snapshot.
            token.awaitCompletion(service.submit(selected) { history ->
                token.check(); check(valid)
                check(history.generation == source.first) { "历史已变化，请重试" }
            })
            return RegexResult(source.first, matches)
        } finally {
            token.cancelled = true
            cancellation.close()
        }
    }
    private data class Result(val output: Map<String, Any?>, val apply: GlobalClipboardEntry? = null,
        val paste: Boolean = false, val restore: Boolean = false, val currentOnly: Boolean = false)
}
