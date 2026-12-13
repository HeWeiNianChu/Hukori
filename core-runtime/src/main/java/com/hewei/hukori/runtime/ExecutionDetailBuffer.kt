package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Bounded capture shared by the executing script and its console callbacks. */
internal class ExecutionDetailBuffer(private val limit: Int = 256 * 1024) {
    private val sections = ArrayList<ResultSection>()
    private var remaining = limit
    private var truncated = false
    @Synchronized fun append(label: String, text: String, nodeId: String = "", kind: String = "output") {
        if (remaining <= 0 || sections.size >= 512) { truncated = true; return }
        var end = 0; var bytes = 0
        while (end < text.length) {
            val cp = Character.codePointAt(text, end)
            val size = when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp < 0x10000 -> 3; else -> 4 }
            if (bytes + size > remaining) break
            bytes += size; end += Character.charCount(cp)
        }
        sections.add(ResultSection(label.take(128), text.substring(0, end), nodeId, kind))
        remaining -= bytes
        if (end < text.length) truncated = true
    }
    private var activeBatches: MutableSet<ApplicationBatchReceipt>? = null

    @Synchronized fun beginBatch(label: String, nodeId: String): ApplicationBatchReceipt {
        val active = activeBatches ?: LinkedHashSet<ApplicationBatchReceipt>().also { activeBatches = it }
        return ApplicationBatchReceipt(label, nodeId).also(active::add)
    }

    @Synchronized fun endBatch(batch: ApplicationBatchReceipt, keepPartial: Boolean) {
        val active = activeBatches ?: return
        if (!active.remove(batch)) return
        if (active.isEmpty()) activeBatches = null
        batch.close(keepPartial)?.let { append(batch.label, ApplicationActionResults.display(it), batch.nodeId) }
    }

    @Synchronized fun sealInterruptedBatches() {
        activeBatches?.toList()?.forEach { endBatch(it, keepPartial = true) }
    }

    @Synchronized fun markTruncated() { truncated = true }
    @Synchronized fun snapshot() = ExecutionDetail(sections.toList(), truncated)
}
