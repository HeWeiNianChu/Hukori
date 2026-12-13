package com.hewei.hukori.screentools.inspire.imageeditor.state

import android.graphics.Color
import com.hewei.hukori.screentools.inspire.imageeditor.model.EditAction
import com.hewei.hukori.screentools.inspire.imageeditor.model.EditorMode
import com.hewei.hukori.screentools.inspire.imageeditor.model.ShapeType

data class EditorUiState(
    val currentMode: EditorMode = EditorMode.NAVIGATE,
    val currentColor: Int = Color.RED,
    val doodleStrokeWidth: Float = 16f,
    val eraserStrokeWidth: Float = 28f,
    val shapeStrokeWidth: Float = 18f,
    val mosaicStrokeWidth: Float = 42f,
    val currentShapeType: ShapeType = ShapeType.RECTANGLE,
    val undoStack: List<EditAction> = emptyList(),
    val redoStack: List<EditAction> = emptyList(),
) {
    val currentStrokeWidth: Float
        get() = brushWidthFor(currentMode)

    val visibleActions: List<EditAction>
        get() = undoStack

    val canUndo: Boolean
        get() = undoStack.isNotEmpty()

    val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    fun brushWidthFor(mode: EditorMode): Float {
        return when (mode) {
            EditorMode.DOODLE -> doodleStrokeWidth
            EditorMode.ERASER -> eraserStrokeWidth
            EditorMode.SHAPE -> shapeStrokeWidth
            EditorMode.MOSAIC -> mosaicStrokeWidth
            EditorMode.NAVIGATE,
            EditorMode.CROP,
            EditorMode.TEXT -> doodleStrokeWidth
        }
    }
}

class EditorSession(
    val limits: HukoriEditorLimits = HukoriEditorLimits(),
    private val onRejected: (String) -> Unit = {},
) : AutoCloseable {
    private var closed = false
    var lastIssue: String? = null
        private set


    fun interface Listener {
        fun onStateChanged(state: EditorUiState)
    }

    private val listeners = linkedSetOf<Listener>()

    var state: EditorUiState = EditorUiState()
        private set

    fun addListener(listener: Listener) {
        check(!closed)
        require(listeners.size < 16 || listener in listeners) { "Too many editor listeners" }
        listeners += listener
        listener.onStateChanged(state)
    }

    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    fun switchMode(mode: EditorMode) {
        updateState { it.copy(currentMode = mode) }
    }

    fun updateColor(color: Int) {
        updateState { it.copy(currentColor = color) }
    }

    fun updateStrokeWidth(strokeWidth: Float) {
        val targetWidth = strokeWidth.coerceAtLeast(1f)
        updateState { current ->
            when (current.currentMode) {
                EditorMode.DOODLE -> current.copy(doodleStrokeWidth = targetWidth)
                EditorMode.ERASER -> current.copy(eraserStrokeWidth = targetWidth)
                EditorMode.SHAPE -> current.copy(shapeStrokeWidth = targetWidth)
                EditorMode.MOSAIC -> current.copy(mosaicStrokeWidth = targetWidth)
                EditorMode.NAVIGATE,
                EditorMode.CROP,
                EditorMode.TEXT -> current
            }
        }
    }

    fun updateStrokeWidthForMode(mode: EditorMode, strokeWidth: Float) {
        val targetWidth = strokeWidth.coerceAtLeast(1f)
        updateState { current ->
            when (mode) {
                EditorMode.DOODLE -> current.copy(doodleStrokeWidth = targetWidth)
                EditorMode.ERASER -> current.copy(eraserStrokeWidth = targetWidth)
                EditorMode.SHAPE -> current.copy(shapeStrokeWidth = targetWidth)
                EditorMode.MOSAIC -> current.copy(mosaicStrokeWidth = targetWidth)
                EditorMode.NAVIGATE,
                EditorMode.CROP,
                EditorMode.TEXT -> current
            }
        }
    }

    fun updateShapeType(shapeType: ShapeType) {
        updateState { it.copy(currentShapeType = shapeType) }
    }

    fun addAction(action: EditAction): Boolean {
        return updateState {
            it.copy(
                undoStack = it.undoStack + limits.snapshot(listOf(action)),
                redoStack = emptyList(),
            )
        }
    }

    fun replaceActions(actions: List<EditAction>): Boolean {
        return updateState {
            it.copy(
                undoStack = limits.snapshot(actions),
                redoStack = emptyList(),
            )
        }
    }

    fun updateTextAction(id: String, transform: (EditAction.Text) -> EditAction.Text) {
        updateState { current ->
            current.copy(
                undoStack = current.undoStack.map { action ->
                    if (action is EditAction.Text && action.id == id) {
                        transform(action)
                    } else {
                        action
                    }
                }
            )
        }
    }

    fun updateShapeAction(id: String, transform: (EditAction.Shape) -> EditAction.Shape) {
        updateState { current ->
            current.copy(
                undoStack = current.undoStack.map { action ->
                    if (action is EditAction.Shape && action.id == id) {
                        transform(action)
                    } else {
                        action
                    }
                }
            )
        }
    }

    fun removeAction(id: String) {
        updateState { current ->
            current.copy(
                undoStack = current.undoStack.filterNot { it.id == id },
                redoStack = current.redoStack.filterNot { it.id == id },
            )
        }
    }

    fun undo() {
        updateState { current ->
            if (current.undoStack.isEmpty()) {
                current
            } else {
                val lastAction = current.undoStack.last()
                current.copy(
                    undoStack = current.undoStack.dropLast(1),
                    redoStack = current.redoStack + lastAction,
                )
            }
        }
    }

    fun redo() {
        updateState { current ->
            if (current.redoStack.isEmpty()) {
                current
            } else {
                val nextAction = current.redoStack.last()
                current.copy(
                    undoStack = current.undoStack + nextAction,
                    redoStack = current.redoStack.dropLast(1),
                )
            }
        }
    }

    fun clearActions() {
        updateState { current ->
            current.copy(
                undoStack = emptyList(),
                redoStack = emptyList(),
            )
        }
    }

    private fun updateState(transform: (EditorUiState) -> EditorUiState): Boolean {
        if (closed) return false
        val next = try {
            transform(state).also {
                if (it.undoStack !== state.undoStack || it.redoStack !== state.redoStack) limits.check(it.undoStack, it.redoStack)
            }
        } catch (error: IllegalArgumentException) {
            lastIssue = error.message ?: "画板编辑超出预算"
            onRejected(requireNotNull(lastIssue))
            return false
        }
        lastIssue = null
        state = next.copy(
            undoStack = if (next.undoStack === state.undoStack) state.undoStack else java.util.Collections.unmodifiableList(ArrayList(next.undoStack)),
            redoStack = if (next.redoStack === state.redoStack) state.redoStack else java.util.Collections.unmodifiableList(ArrayList(next.redoStack)),
        )
        listeners.toList().forEach { if (!closed && it in listeners) it.onStateChanged(state) }
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        listeners.clear()
        state = EditorUiState()
        lastIssue = null
    }
}
