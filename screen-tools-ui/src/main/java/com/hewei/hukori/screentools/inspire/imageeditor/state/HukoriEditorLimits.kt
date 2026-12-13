package com.hewei.hukori.screentools.inspire.imageeditor.state

import com.hewei.hukori.screentools.inspire.imageeditor.model.EditAction
import com.hewei.hukori.screentools.inspire.imageeditor.model.EditorPoint
import java.util.Collections

/** Refuse an over-budget edit atomically, never silently truncate older strokes or saved data. */
data class HukoriEditorLimits(
    val actions: Int = 1024,
    val points: Int = 262_144,
    val pointsPerStroke: Int = 32_768,
    val textUnits: Int = 65_536,
    val retainedBytes: Long = 16L * 1024 * 1024,
) {
    init { require(actions > 0 && points > 0 && pointsPerStroke > 0 && textUnits > 0 && retainedBytes > 0) }
    fun check(undo: List<EditAction>, redo: List<EditAction>) {
        require(undo.size.toLong() + redo.size <= actions) { "画板历史已达到上限，请导出后新建画板" }
        var count = 0L; var text = 0L; var bytes = 0L
        val ids = HashSet<String>()
        (undo.asSequence() + redo.asSequence()).forEach { action ->
            require(action.id.isNotBlank() && action.id.length <= 128 && ids.add(action.id)) { "画板条目身份无效或重复" }
            bytes += 128L + action.id.length * 2L
            fun width(value: Float) { require(value.isFinite() && value > 0f && value <= 1_000_000f) { "画笔尺寸无效" } }
            fun point(p: EditorPoint) { require(p.x.isFinite() && p.y.isFinite() && kotlin.math.abs(p.x) <= 1_000_000f && kotlin.math.abs(p.y) <= 1_000_000f) { "画板坐标无效" } }
            fun path(values: List<EditorPoint>) {
                require(values.isNotEmpty() && values.size <= pointsPerStroke) { "单条笔画已达到上限，请分段绘制" }
                count += values.size; bytes += values.size * 32L
                require(count <= points) { "画板笔画点数已达到上限，请导出后新建画板" }
                values.forEach(::point)
            }
            when (action) {
                is EditAction.Doodle -> { width(action.strokeWidth); path(action.points) }
                is EditAction.Mosaic -> { width(action.strokeWidth); path(action.points) }
                is EditAction.Shape -> { width(action.strokeWidth); point(action.start); point(action.end) }
                is EditAction.Text -> { width(action.textSize); point(action.anchor); text += action.text.length; bytes += action.text.length * 2L }
            }
            require(text <= textUnits && bytes <= retainedBytes) { "画板内容已达到内存上限，请导出后新建画板" }
        }
    }
    fun snapshot(actions: List<EditAction>): List<EditAction> {
        check(actions, emptyList())
        return Collections.unmodifiableList(actions.map { action ->
        when (action) {
            is EditAction.Doodle -> action.copy(points = Collections.unmodifiableList(ArrayList(action.points)))
            is EditAction.Mosaic -> action.copy(points = Collections.unmodifiableList(ArrayList(action.points)))
            else -> action
        }
    })
    }
}
