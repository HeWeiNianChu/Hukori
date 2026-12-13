package com.hewei.hukori.hook

import android.view.View
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap

/** Exact, borrowed state-editor ownership. No key dispatch or second InputConnection. */
internal class ComposeEditorBindings private constructor(private val loader: ClassLoader) {
    private fun type(name: String) = Class.forName(name, false, loader)
    private fun field(owner: Class<*>, name: String, expected: Class<*>): Field =
        owner.getDeclaredField(name).apply {
            check(type == expected) { "Compose $name 字段类型未匹配" }
            isAccessible = true
        }
    private fun method(owner: Class<*>, name: String, result: Class<*>, vararg parameters: Class<*>): Method =
        owner.getDeclaredMethod(name, *parameters).apply {
            check(returnType == result) { "Compose $name 返回类型未匹配" }
            isAccessible = true
        }

    private val hostType = type(HOST)
    private val semanticsType = type("androidx.compose.ui.semantics.SemanticsOwner")
    private val mapType = type("androidx.collection.IntObjectMap")
    private val layoutType = type("androidx.compose.ui.node.LayoutNode")
    private val ownerType = type("androidx.compose.ui.node.Owner")
    private val chainType = type("androidx.compose.ui.node.NodeChain")
    private val nodeType = type("androidx.compose.ui.Modifier\$Node")
    private val editorType = type("androidx.compose.foundation.text.input.internal.TextFieldDecoratorModifierNode")
    private val transformedType = type("androidx.compose.foundation.text.input.internal.TransformedTextFieldState")
    private val stateType = type("androidx.compose.foundation.text.input.TextFieldState")
    private val intType = Int::class.javaPrimitiveType!!
    private val boolType = Boolean::class.javaPrimitiveType!!
    private val semantics = method(hostType, "getSemanticsOwner", semanticsType)
    private val layouts = field(semanticsType, "nodes", mapType)
    private val lookup = method(mapType, "get", Any::class.java, intType)
    private val layoutId = field(layoutType, "semanticsId", intType)
    private val layoutOwner = field(layoutType, "owner", ownerType)
    private val chain = field(layoutType, "nodes", chainType)
    private val head = field(chainType, "head", nodeType)
    private val child = field(nodeType, "child", nodeType)
    private val attached = field(nodeType, "isAttached", boolType)
    private val enabled = field(editorType, "enabled", boolType)
    private val readOnly = field(editorType, "readOnly", boolType)
    private val focused = method(editorType, "isFocused", boolType)
    private val transformed = field(editorType, "textFieldState", transformedType)
    private val original = field(transformedType, "textFieldState", stateType)
    private val undo by lazy { runCatching { Undo() } }
    private val selection by lazy { runCatching { Selection() } }

    private inner class Undo {
        private val undoType = type("androidx.compose.foundation.text.input.UndoState")
        val history = method(stateType, "getUndoState", undoType)
        val canUndo = method(undoType, "getCanUndo", boolType)
        val canRedo = method(undoType, "getCanRedo", boolType)
        val undo = method(undoType, "undo", Void.TYPE)
        val redo = method(undoType, "redo", Void.TYPE)
    }

    private inner class Selection {
        private val selectionType = type("androidx.compose.foundation.text.input.internal.selection.TextFieldSelectionState")
        private val toolbarType = type("androidx.compose.foundation.text.input.internal.selection.TextToolbarState")
        private val textType = type("androidx.compose.foundation.text.input.TextFieldCharSequence")
        private val layoutStateType = type("androidx.compose.foundation.text.input.internal.TextLayoutState")
        private val resultType = type("androidx.compose.ui.text.TextLayoutResult")
        private val inputType = type("androidx.compose.ui.text.TextLayoutInput")
        private val annotatedType = type("androidx.compose.ui.text.AnnotatedString")
        private val longType = Long::class.javaPrimitiveType!!
        val owner = field(editorType, "textFieldSelectionState", selectionType)
        val visual = method(transformedType, "getVisualText", textType)
        val range = field(textType, "selection", longType)
        val layoutState = field(editorType, "textLayoutState", layoutStateType)
        val result = method(layoutStateType, "getLayoutResult", resultType)
        val input = method(resultType, "getLayoutInput", inputType)
        val text = method(inputType, "getText", annotatedType)
        val word = method(resultType, "getWordBoundary--jx7JFs", longType, intType)
        val select = method(transformedType, "selectCharsIn-5zc-tL8", Void.TYPE, longType)
        val touch = method(selectionType, "isInTouchMode", boolType)
        val toolbar = method(selectionType, "updateTextToolbarState", Void.TYPE, toolbarType)
        val selecting = toolbarType.enumConstants.single { (it as Enum<*>).name == "Selection" }
        val deselect = method(selectionType, "deselect", Void.TYPE)
    }

    private class Target(val layout: Any, val node: Any, val transformed: Any)

    private fun target(view: View, semanticsId: Int): Target {
        check(hostType.isInstance(view)) { "Compose 输入宿主已改变" }
        val layout = lookup.invoke(layouts.get(semantics.invoke(view)), semanticsId)
            ?: throw CapabilityUnavailable("当前虚拟节点没有对应的 Compose 编辑布局")
        check(layoutType.isInstance(layout) && layoutId.getInt(layout) == semanticsId && layoutOwner.get(layout) === view) {
            "Compose 编辑布局归属已改变"
        }
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        var cursor = head.get(chain.get(layout))
        var selected: Any? = null
        while (cursor != null) {
            check(seen.size < 256 && seen.add(cursor)) { "Compose 修饰链超出预算或存在环" }
            if (editorType.isInstance(cursor)) {
                check(selected == null) { "Compose 编辑节点不唯一" }
                selected = cursor
            }
            cursor = child.get(cursor)
        }
        val node = selected ?: throw CapabilityUnavailable("当前虚拟节点没有匹配的 Compose 状态编辑器")
        check(attached.getBoolean(node) && enabled.getBoolean(node) && !readOnly.getBoolean(node) && focused.invoke(node) == true) {
            "Compose 编辑目标已失去焦点或不可编辑"
        }
        val state = requireNotNull(transformed.get(node))
        return Target(layout, node, state)
    }

    private fun sameTarget(view: View, semanticsId: Int, expected: Target, validate: () -> Unit) {
        validate()
        val current = target(view, semanticsId)
        check(current.layout === expected.layout && current.node === expected.node && current.transformed === expected.transformed) {
            "Compose 编辑目标已改变；未重试"
        }
    }

    /** A missing optional selection contract must not disable the existing stop fallback. */
    fun supports(action: String): Boolean = when (action) {
        "UNDO", "REDO" -> undo.isSuccess
        "START_SELECTION", "STOP_SELECTION" -> selection.isSuccess
        else -> false
    }

    fun execute(view: View, semanticsId: Int, action: String, validate: () -> Unit) {
        require(action in setOf("UNDO", "REDO", "START_SELECTION", "STOP_SELECTION"))
        // Resolve the complete operation contract before changing any editor state.
        val historyBinding = if (action == "UNDO" || action == "REDO") undo.getOrThrow() else null
        val selectionBinding = if (historyBinding == null) selection.getOrThrow() else null
        validate()
        val selected = target(view, semanticsId)
        if (historyBinding != null) {
            val stack = requireNotNull(historyBinding.history.invoke(original.get(selected.transformed)))
            val possible = if (action == "UNDO") historyBinding.canUndo else historyBinding.canRedo
            if (possible.invoke(stack) != true) throw CapabilityUnavailable("目标当前没有可${if (action == "UNDO") "撤销" else "重做"}的编辑")
            sameTarget(view, semanticsId, selected, validate)
            check(historyBinding.history.invoke(original.get(selected.transformed)) === stack) { "Compose 撤销历史已改变；未提交操作" }
            (if (action == "UNDO") historyBinding.undo else historyBinding.redo).invoke(stack)
            return
        }
        val binding = requireNotNull(selectionBinding)
        val owner = requireNotNull(binding.owner.get(selected.node))
        if (action == "STOP_SELECTION") {
            sameTarget(view, semanticsId, selected, validate)
            binding.deselect.invoke(owner)
            sameTarget(view, semanticsId, selected, validate)
            val current = binding.range.getLong(binding.visual.invoke(selected.transformed))
            check((current shr 32).toInt() == current.toInt()) { "编辑器未确认结束选择；未重试" }
            return
        }
        if (binding.touch.invoke(owner) != true) throw CapabilityUnavailable("目标编辑器当前不处于触摸选择模式")
        val visual = binding.visual.invoke(selected.transformed) as CharSequence
        val range = binding.range.getLong(visual)
        val start = (range shr 32).toInt()
        val end = range.toInt()
        require(visual.isNotEmpty() && visual.length <= 262144 && start in 0..visual.length && end in 0..visual.length) {
            "输入框没有可选择的文本、有效光标或超出选择预算"
        }
        if (start == end) {
            val layout = binding.result.invoke(binding.layoutState.get(selected.node))
                ?: throw CapabilityUnavailable("目标编辑器尚未完成文字布局")
            val laidOut = binding.text.invoke(binding.input.invoke(layout)) as CharSequence
            check(visual.length == laidOut.length && visual.indices.all { visual[it] == laidOut[it] }) {
                "目标文字与当前布局不一致；未调整选区"
            }
            var probe = if (end == visual.length) end - 1 else end
            if (probe > 0 && Character.isLowSurrogate(visual[probe]) && Character.isHighSurrogate(visual[probe - 1])) probe--
            val word = binding.word.invoke(layout, probe) as Long
            val wordStart = (word shr 32).toInt()
            val wordEnd = word.toInt()
            check(wordStart in 0 until wordEnd && wordEnd <= visual.length) { "目标布局没有有效词边界；未调整选区" }
            sameTarget(view, semanticsId, selected, validate)
            binding.select.invoke(selected.transformed, word)
        }
        sameTarget(view, semanticsId, selected, validate)
        check(binding.owner.get(selected.node) === owner) { "选择状态所属编辑器已改变；未请求工具栏" }
        val current = binding.visual.invoke(selected.transformed)
        val selectedRange = binding.range.getLong(current)
        check((selectedRange shr 32).toInt() != selectedRange.toInt()) { "编辑器没有接受非空选区；未请求工具栏、未重试" }
        // The normal editor observer renders its toolbar. This return acknowledges the
        // selection request; UI visibility is verified separately after rendering.
        binding.toolbar.invoke(owner, binding.selecting)
    }

    companion object {
        private const val HOST = "androidx.compose.ui.platform.AndroidComposeView"
        fun prepare(view: View): ComposeEditorBindings? {
            if (generateSequence<Class<*>>(view.javaClass) { it.superclass }.none { it.name == HOST }) return null
            return ComposeEditorBindings(requireNotNull(view.javaClass.classLoader))
        }
    }
}
