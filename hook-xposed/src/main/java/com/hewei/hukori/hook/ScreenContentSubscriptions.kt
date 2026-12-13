package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.*

internal class ScreenContentSubscriptions(private val engine: ScreenContentEngine,
    private val errors: MutableMap<String, String>,
    private val emit: (Long,Long,()->TriggerEvent) -> Unit) : AutoCloseable {
    private data class Entry(val spec: TriggerSpec, val handle: AutoCloseable)
    private val entries = HashMap<String,Entry>()
    @Volatile private var revision = 0L
    fun update(plan: TriggerRouter.Plan) {
        try {
            val changed = replace(plan)
            // A failed final removal may already have detached the local handle. Reconcile the
            // actual port once on the next plan before marking an unchanged plan healthy.
            if (!changed && ScreenContent.SUBSCRIPTION_ERROR in errors) engine.reapplyInterests()
            errors.remove(ScreenContent.SUBSCRIPTION_ERROR)
        } catch (failure: Throwable) {
            recordFailure(failure)
        }
    }

    private fun recordFailure(failure: Throwable) {
        errors[ScreenContent.SUBSCRIPTION_ERROR] = "屏幕采集不可用：${failure.message ?: failure.javaClass.simpleName}".take(512)
    }

    private fun replace(plan: TriggerRouter.Plan): Boolean {
        var changed = false
        revision=plan.revision
        val rows=plan.byKey[ScreenContent.WATCH].orEmpty().associateBy { "${it.rule.id}:${it.trigger.id}" }
        entries.keys.toList().filter { key -> rows[key]?.trigger?.spec != entries[key]?.spec }.forEach { entries.remove(it)?.handle?.close(); changed = true }
        rows.forEach { (key,row) -> if(key !in entries) {
            val spec=ScreenContent.watch(row.trigger.spec)
            val handle=engine.subscribe(key,spec) { hit ->
                val original=hit.match.snapshot
                val matched=if(hit.occurrence==ScreenOccurrence.DISAPPEARED)hit.previous else hit.match.nodes
                val selected=if(spec.fullSnapshot)original else original.copy(nodes=matched,windows=original.windows.filter { w -> matched.any { it.windowId==w.id } })
                val bytes=4096L+original.nodes.sumOf(ScreenContentBudget::estimate)+hit.previous.sumOf(ScreenContentBudget::estimate)
                // Keep immutable nodes in the queue; JSON is materialized only when the event is consumed.
                emit(revision,bytes) {
                val body=selected.json()
                val values=buildJsonObject {
                    put("ruleId",row.rule.id);put("triggerId",row.trigger.id);put("configurationKey",ScreenContent.configurationKey(row.trigger.spec.configuration));put("occurrence",hit.occurrence.name)
                    put("screen",body);put("screenJson",body.toString());put("matchedNodes",Wire.json.encodeToJsonElement(matched))
                    put("text",matched.map(ScreenNode::readableText).filter(String::isNotBlank).joinToString("\n"))
                    put("displayId",original.displayId);put("complete",original.complete);put("queryComplete",original.completeFor(spec.query))
                }
                TriggerEvent(provider=ScreenContent.WATCH,userId=original.userId,capturedNanos=original.capturedNanos,values=values,truncated=!original.completeFor(spec.query))
                }
            }
            entries[key]=Entry(row.trigger.spec,handle)
            changed = true
        } }
        return changed
    }
    override fun close() {
        var failure:Throwable?=null
        entries.values.forEach { try {it.handle.close()} catch(t:Throwable) {if(failure==null)failure=t else failure!!.addSuppressed(t)} }
        val retryEmpty = entries.isEmpty() && ScreenContent.SUBSCRIPTION_ERROR in errors
        entries.clear()
        engine.reset()
        if (retryEmpty) runCatching { engine.reapplyInterests() }.onFailure { failure = it }
        failure?.let { recordFailure(it); throw it }
        errors.remove(ScreenContent.SUBSCRIPTION_ERROR)
    }
}
