package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.util.concurrent.TimeUnit

/** Uses the engine's existing isolated regex service; no pattern runs on the history writer. */
internal class ClipboardRegexMatching(
    private val evaluate: (Int, String, RunToken) -> PendingAction,
) {
    fun match(plan: SystemControlPlan, texts: List<String>, parent: RunToken): Set<Int> {
        parent.check()
        require(texts.size <= 50)
        val spec = TextMatchSpec(
            patterns = plan.values["text"].orEmpty().lines().filter(String::isNotBlank),
            mode = TextMatchMode.valueOf(plan.values["textMode"] ?: "CONTAINS"),
            combination = MatchCombination.valueOf(plan.values["textCombination"] ?: "ANY"),
        )
        val payload = buildJsonObject {
            put("text", Wire.json.encodeToJsonElement(spec))
            put("description", Wire.json.encodeToJsonElement(TextMatchSpec()))
            put("rows", JsonArray(texts.map { text -> buildJsonObject {
                put("text", JsonArray(listOf(JsonPrimitive(text))))
                put("description", JsonArray(emptyList()))
            } }))
        }.toString()
        require(payload.toByteArray(Charsets.UTF_8).size <= InputTargetMatchProtocol.MAX_WIRE_BYTES)
        val token = RunToken.forScope(parent.executionScope).apply {
            deadlineNanos = minOf(parent.deadlineNanos, System.nanoTime() + TimeUnit.SECONDS.toNanos(3))
        }
        val cancellation = parent.onCancellation { token.cancelled = true }
        try {
            token.check()
            val answer = token.awaitCompletion(evaluate(token.executionScope.toInt(), payload, token).future) as? Map<*, *>
                ?: error("剪贴板正则返回格式无效")
            token.check()
            val evaluated = answer["evaluated"] as? Number
            require(evaluated?.toDouble() == texts.size.toDouble()) { "剪贴板正则未确认完整批次" }
            val indices = answer["matches"] as? List<*> ?: error("剪贴板正则返回序号无效")
            val matched = LinkedHashSet<Int>()
            indices.forEach { raw ->
                val number = raw as? Number ?: error("剪贴板正则返回序号无效")
                val index = number.toInt()
                require(number.toDouble() == index.toDouble() && index in texts.indices && matched.add(index))
            }
            return matched
        } finally { token.cancelled = true; cancellation.close() }
    }
}
