package com.hewei.hukori.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

/** Per-field snapshots, matching ShortX's back/forward input history. IME composition is one edit. */
internal class InputEditHistory(initial: String) {
    val state = TextFieldState(initial, TextRange(initial.length))
    val value: TextFieldValue get() = TextFieldValue(state.text.toString(), state.selection, state.composition)
    private var recorded = TextFieldValue(initial, TextRange(initial.length))
    private fun assign(next: TextFieldValue) {
        if (state.text.toString() != next.text || state.selection != next.selection || state.composition != null) state.edit {
            replace(0, length, next.text); selection = next.selection
        }
        recorded = next
    }
    /** Record native IME/selection changes without feeding them back into its editing buffer. */
    fun observe() { record(value) }
    private val past = ArrayList<TextFieldValue>()
    private val future = ArrayList<TextFieldValue>()
    private var compositionStart: TextFieldValue? = null
    var canBack by mutableStateOf(false); private set
    var canForward by mutableStateOf(false); private set
    private fun publish() { canBack = past.isNotEmpty() || compositionStart?.text?.let { it != value.text } == true; canForward = future.isNotEmpty() }
    private fun remember(before: TextFieldValue) { past.add(before.copy(composition = null)); while(past.size > 1 && (past.size > 100 || past.sumOf { it.text.length } > 16384)) past.removeAt(0); future.clear() }
    private fun record(next: TextFieldValue) {
        if(next.composition != null) {
            if(compositionStart == null) compositionStart = recorded.copy(composition = null)
            if(next.text != recorded.text) future.clear()
        } else {
            val before = compositionStart ?: recorded
            if(before.text != next.text) remember(before)
            compositionStart = null
        }
        recorded = next; publish()
    }
    fun edit(next: TextFieldValue) { record(next); assign(next); publish() }
    fun external(text: String) { if(value.text != text) { assign(TextFieldValue(text, TextRange(value.selection.end.coerceAtMost(text.length)))); past.clear(); future.clear(); compositionStart = null; publish() } }
    fun insert(text: String) {
        if(text.isEmpty()) return
        observe()
        commitComposition()
        val start=value.selection.min; val end=value.selection.max
        edit(TextFieldValue(value.text.replaceRange(start,end,text), TextRange(start + text.length)))
    }
    private fun commitComposition() {
        compositionStart?.let { if(it.text != value.text) remember(it) }
        compositionStart=null; assign(value.copy(composition=null)); publish()
    }
    fun back() { observe(); commitComposition(); if(past.isNotEmpty()) { future.add(value); assign(past.removeAt(past.lastIndex)); publish() } }
    fun forward() { observe(); commitComposition(); if(future.isNotEmpty()) { past.add(value); assign(future.removeAt(future.lastIndex)); publish() } }
    companion object {
        val Saver = listSaver<InputEditHistory, Any>(save = { history ->
            history.observe()
            fun TextFieldValue.parts(): List<Any> = listOf(text,selection.start,selection.end)
            val pending = history.compositionStart?.takeIf { it.text != history.value.text }
            val savedPast = history.past + listOfNotNull(pending)
            listOf(savedPast.size, history.future.size) + history.value.parts() +
                savedPast.flatMap { it.parts() } + history.future.flatMap { it.parts() }
        }, restore = { raw ->
            var i=2
            fun read(): TextFieldValue { val text=raw[i++] as String; val a=raw[i++] as Int; val b=raw[i++] as Int; return TextFieldValue(text,TextRange(a,b)) }
            InputEditHistory("").apply { assign(read()); repeat(raw[0] as Int) { past.add(read()) }; repeat(raw[1] as Int) { future.add(read()) }; publish() }
        })
    }
}
