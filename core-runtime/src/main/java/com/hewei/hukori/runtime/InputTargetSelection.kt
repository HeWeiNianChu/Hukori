package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/** Only detached strings cross this internal operation; never a View, node handle or global matcher. */
internal object InputTargetMatchProtocol {
    const val PROVIDER = "hukori.internal.input_target_match"
    const val MAX_WIRE_BYTES = 512 * 1024
    private const val MAX_ROWS = 128

    fun needsIsolation(spec: InputTargetSpec): Boolean = listOf(spec.text, spec.description).any {
        it.patterns.any(String::isNotBlank) && it.mode in setOf(TextMatchMode.REGEX_FULL, TextMatchMode.REGEX_CONTAINS)
    }
    private fun header(spec: InputTargetSpec) = buildJsonObject {
        put("text", Wire.json.encodeToJsonElement(spec.text))
        put("description", Wire.json.encodeToJsonElement(spec.description))
    }
    data class Batch(val start: Int, val count: Int, val payload: String)
    /** Whole candidates are batched. An oversized row fails explicitly, never matches a prefix. */
    fun batches(spec: InputTargetSpec, candidates: List<ScreenNode>, check: () -> Unit): Sequence<Batch> = sequence {
        val head = header(spec)
        fun encode(rows: List<JsonObject>) = JsonObject(head + ("rows" to JsonArray(rows))).toString()
        val overhead = encode(emptyList()).toByteArray(Charsets.UTF_8).size
        require(overhead <= MAX_WIRE_BYTES) { "输入目标正则配置超出传输预算" }
        var start = 0
        var rows = ArrayList<JsonObject>()
        var bytes = overhead
        candidates.forEachIndexed { index, node ->
            check()
            val row = buildJsonObject {
                put("text", JsonArray(listOfNotNull(node.text, node.hintText.takeIf { node.text.isNullOrEmpty() }).map(::JsonPrimitive)))
                put("description", JsonArray(listOfNotNull(node.contentDescription).map(::JsonPrimitive)))
            }
            val size = row.toString().toByteArray(Charsets.UTF_8).size
            require(size + overhead <= MAX_WIRE_BYTES) { "单个输入目标的完整文本超出正则传输预算" }
            if (rows.isNotEmpty() && (rows.size == MAX_ROWS || bytes + 1 + size > MAX_WIRE_BYTES)) {
                yield(Batch(start, rows.size, encode(rows))); start = index; rows = ArrayList(); bytes = overhead
            }
            bytes += size + if (rows.isEmpty()) 0 else 1
            rows.add(row)
        }
        if (rows.isNotEmpty() || candidates.isEmpty()) yield(Batch(start, rows.size, encode(rows)))
    }
    /** Called exclusively by the isolated service's evaluation worker (host fixtures are separate). */
    fun evaluate(raw: String, patterns: MutableMap<String, Pattern>): JsonObject {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_WIRE_BYTES) { "输入目标正则请求过大" }
        val input = Wire.json.parseToJsonElement(raw).jsonObject
        fun matcher(key: String): (List<String>) -> Boolean {
            val spec = Wire.json.decodeFromJsonElement<TextMatchSpec>(input.getValue(key))
            require(spec.patterns.size <= 128 && spec.patterns.sumOf { it.length.toLong() } <= 32768) { "输入目标正则配置超出预算" }
            val values = spec.patterns.filter(String::isNotBlank)
            // Invalid patterns are errors even when no candidate would match, never ordinary false.
            val compiled = if (spec.mode in setOf(TextMatchMode.REGEX_FULL, TextMatchMode.REGEX_CONTAINS))
                values.associateWith { pattern -> patterns[pattern] ?: Pattern.compile(pattern).also { patterns[pattern] = it } }
            else emptyMap()
            return { actual ->
                fun matches(pattern: String) = actual.any { value -> when (spec.mode) {
                    TextMatchMode.EXACT -> value == pattern
                    TextMatchMode.CONTAINS -> value.contains(pattern)
                    TextMatchMode.REGEX_FULL -> compiled.getValue(pattern).matcher(value).matches()
                    TextMatchMode.REGEX_CONTAINS -> compiled.getValue(pattern).matcher(value).find()
                } }
                values.isEmpty() || if (spec.combination == MatchCombination.ALL) values.all(::matches) else values.any(::matches)
            }
        }
        val text = matcher("text"); val description = matcher("description")
        val rows = input.getValue("rows").jsonArray
        require(rows.size <= MAX_ROWS) { "输入目标候选数量超出批次预算" }
        val matched = buildJsonArray {
            rows.forEachIndexed { index, value ->
                val row = value.jsonObject
                fun strings(key: String, max: Int) = row.getValue(key).jsonArray.also { require(it.size <= max) }.map {
                    val p = it.jsonPrimitive; require(p.isString); p.content
                }
                if (text(strings("text", 2)) && description(strings("description", 1))) add(JsonPrimitive(index))
            }
        }
        return buildJsonObject { put("evaluated", rows.size); put("matches", matched) }
    }
}

/** Structural filtering stays local; potentially unbounded backtracking uses the engine-owned pool. */
internal class InputTargetSelection(private val evaluate: (Int, String, RunToken) -> PendingAction) {
    fun select(snapshot: ScreenSnapshot, spec: InputTargetSpec, editable: Boolean, uniqueEditable: Boolean,
               parent: RunToken): ScreenNode? {
        parent.check()
        val selector = InputTargetSelector(spec)
        if (!InputTargetMatchProtocol.needsIsolation(spec)) {
            return (if (uniqueEditable) selector.editableTarget(snapshot) else selector.select(snapshot, editable)).also { parent.check() }
        }
        val candidates = selector.structuralCandidates(snapshot, if (uniqueEditable) false else editable)
        // This is an execution budget for matching one snapshot, independent of how long we await a real screen event.
        val token = RunToken().apply {
            executionScope = parent.executionScope
            deadlineNanos = minOf(parent.deadlineNanos, System.nanoTime() + TimeUnit.SECONDS.toNanos(3))
        }
        val cancellation = parent.onCancellation { token.cancelled = true }
        try {
            val matches = ArrayList<ScreenNode>()
            for ((start, batchCount, raw) in InputTargetMatchProtocol.batches(spec, candidates, token::check)) {
                token.check()
                val response = token.awaitCompletion(evaluate(snapshot.userId, raw, token).future)
                val result = response as? Map<*, *> ?: error("输入目标正则返回了无效结果")
                val evaluated = result["evaluated"] as? Number
                require(evaluated?.toDouble() == batchCount.toDouble()) { "输入目标正则没有确认完整批次" }
                val indices = result["matches"] as? List<*> ?: error("输入目标正则返回了无效匹配序号")
                var previous = -1
                indices.forEach { value ->
                    val number = value as? Number ?: error("输入目标正则返回了无效序号")
                    val index = number.toInt()
                    require(number.toDouble() == index.toDouble() && index > previous && index in 0 until batchCount) { "输入目标正则返回了重复、乱序或越界序号" }
                    matches.add(candidates[start + index]); previous = index
                }
            }
            parent.check(); token.check()
            return selector.selectCandidates(matches, uniqueEditable)
        } finally {
            token.cancelled = true
            cancellation.close()
        }
    }
}
