package com.hewei.hukori.validation

import androidx.compose.foundation.pager.PagerState
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import org.json.JSONArray
import org.json.JSONObject

/** Read-only diagnostics for this fixture's own two-page picker, pinned to Compose 1.12.1.
 * Resolve three source-verified references; never enumerate a heap or change scrolling state. */
internal class ApplicationPickerPagerProbe {
    private val ownerClass = Class.forName(
        "androidx.compose.foundation.lazy.layout.LazyLayoutSemanticsModifierNode"
    )
    private val semanticState = ownerClass.getDeclaredField("state").apply { isAccessible = true }
    private val pagerSemanticClass = Class.forName(
        "androidx.compose.foundation.pager.LazyLayoutSemanticStateKt\$LazyLayoutSemanticState\$1"
    )
    private val pagerField = pagerSemanticClass.getDeclaredField("\$state").apply { isAccessible = true }
    private val directionGetter = PagerState::class.java.declaredMethods.single {
        it.name.startsWith("getUpDownDifference-") && it.parameterCount == 0
    }.apply { isAccessible = true }

    fun snapshot(nodes: List<SemanticsNode>): JSONArray = JSONArray().also { output ->
        for (node in nodes) {
            if (!node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) ||
                !node.config.contains(SemanticsProperties.CollectionInfo)) continue
            val range = node.config[SemanticsProperties.HorizontalScrollAxisRange]
            val collection = node.config[SemanticsProperties.CollectionInfo]
            if (collection.rowCount != 1 || collection.columnCount != 2) continue
            val bounds = node.boundsInWindow
            if (bounds.width <= 0f || bounds.height <= 0f) continue
            val closure = range.value
            // D8 may name this captured field f$0 instead of this$0. Check its actual
            // value against the exact source class, without traversing other objects.
            val owner = closure.javaClass.declaredFields.mapNotNull { field ->
                field.isAccessible = true
                field.get(closure)?.takeIf { ownerClass.isInstance(it) }
            }.single()
            val semantics = semanticState.get(owner)
            // Miuix TabRow also exposes a two-column horizontal LazyRow. It is not a pager.
            if (!pagerSemanticClass.isInstance(semantics)) continue
            val pager = pagerField.get(semantics) as PagerState
            val packed = directionGetter.invoke(pager) as Long
            val layout = pager.layoutInfo
            output.put(JSONObject().put("semanticsId", node.id).put("identity", System.identityHashCode(pager))
                .put("currentPage", pager.currentPage).put("settledPage", pager.settledPage)
                .put("targetPage", pager.targetPage).put("offsetFraction", pager.currentPageOffsetFraction.toDouble())
                .put("scrolling", pager.isScrollInProgress).put("canForward", pager.canScrollForward)
                .put("canBackward", pager.canScrollBackward).put("pageSize", layout.pageSize)
                .put("pageSpacing", layout.pageSpacing).put("reverseLayout", layout.reverseLayout)
                .put("gestureDeltaX", Float.fromBits((packed ushr 32).toInt()).toDouble())
                .put("gestureDeltaY", Float.fromBits(packed.toInt()).toDouble())
                .put("scrollOffset", range.value().toDouble()).put("maxScrollOffset", range.maxValue().toDouble())
                .put("left", bounds.left.toDouble()).put("right", bounds.right.toDouble())
                .put("top", bounds.top.toDouble()).put("bottom", bounds.bottom.toDouble())
                .put("pages", JSONArray().also { pages ->
                    layout.visiblePagesInfo.forEach { pages.put(JSONObject().put("index", it.index).put("offset", it.offset)) }
                }))
        }
        check(output.length() in 1..2) { "Expected a visible owned application pager" }
    }
}
