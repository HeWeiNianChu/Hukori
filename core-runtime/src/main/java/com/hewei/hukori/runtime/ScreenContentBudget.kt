package com.hewei.hukori.runtime

import com.hewei.hukori.model.ScreenNode

/** Conservative retained-size estimate, in addition to traversal and wire budgets. */
object ScreenContentBudget {
    const val MAX_RETAINED_BYTES=16L*1024*1024
    fun estimate(node:ScreenNode):Long = 768L + 48L*node.childIds.size + 192L*(node.characterBounds?.size ?: 0) +
        2L*(listOf(node.text,node.contentDescription,node.hintText,node.stateDescription,node.errorText,node.tooltipText,node.viewId,node.className)
            .sumOf{it?.length?.toLong() ?: 0L}+node.extras.toString().length+node.actions.values.sumOf{it?.length?.toLong() ?: 0L})
}
