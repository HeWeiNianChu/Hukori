package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import top.yukonga.miuix.kmp.basic.*

internal data class ReferenceEditorScope(val vm: HukoriViewModel, val rule: RuleDefinition, val nodeId: String, val kind: CapabilityKind, val persisted: Boolean, val inputState: SaveableStateHolder, val editKey:String = "")
internal val LocalReferenceEditor = staticCompositionLocalOf<ReferenceEditorScope?> { null }
internal val LocalFormWindow = staticCompositionLocalOf { false }

@Composable internal fun NodeInputScope(vm: HukoriViewModel, edit: NodeEditSession, content: @Composable () -> Unit) {
    val rule by edit.child.working.collectAsState()
    val inputState=rememberSaveableStateHolder()
    CompositionLocalProvider(LocalReferenceEditor provides ReferenceEditorScope(vm,rule,edit.id,edit.kind,edit.commandPersisted,inputState,edit.key)) {
        Box(Modifier.testTag("node_editor_${edit.key}")) { content() }
    }
}

internal fun referenceContext(scope: ReferenceEditorScope): List<ContextFieldDescriptor> {
    val rule=scope.rule
    val fields=rule.triggerInstances()
        .filter { it.enabled && !(scope.kind == CapabilityKind.TRIGGER && it.id == scope.nodeId) }
        .flatMap { NodeContextRegistry.fields(NodeFragment(CapabilityKind.TRIGGER,trigger=it),it.component?.let(scope.vm.repo::cachedCapability)) }
        .toMutableList()
    if(scope.kind!=CapabilityKind.TRIGGER)NodeTree.preceding(rule,scope.nodeId).forEach { entry ->
        fields += NodeContextRegistry.fields(NodeFragment(entry.kind,node=entry.node),entry.node.component?.let(scope.vm.repo::cachedCapability))
    }
    return fields.distinctBy { it.key }
}

@Composable internal fun ReferenceInput(label: String, text: String, multiline: Boolean, fieldKey: String, sharedHistory: InputEditHistory? = null, inputActive: () -> Boolean = { true }, keyboardOptions: KeyboardOptions = KeyboardOptions.Default, change: (String) -> Unit) {
    val editor=LocalReferenceEditor.current
    if(editor!=null)editor.inputState.SaveableStateProvider("${editor.nodeId}:$fieldKey") { ReferenceInputContent(label,text,multiline,sharedHistory,inputActive,keyboardOptions,change) }
    else ReferenceInputContent(label,text,multiline,sharedHistory,inputActive,keyboardOptions,change)
}

@Composable private fun ReferenceInputContent(label: String, text: String, multiline: Boolean, sharedHistory: InputEditHistory?, inputActive: () -> Boolean, keyboardOptions: KeyboardOptions, change: (String) -> Unit) {
    val editor=LocalReferenceEditor.current
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    // The owner changes pages before recomposition can update the local active flag.
    // Reject focus-loss callbacks from that previous presentation immediately.
    val currentInputActive by rememberUpdatedState(inputActive)
    fun acceptsInput() = alive && active && currentInputActive()
    // Repeated presentations may share the owning draft's history, while each
    // presentation keeps its own focus/tools state under a distinct provider key.
    val history=sharedHistory ?: rememberSaveable(editor?.rule?.id,editor?.nodeId,label,saver=InputEditHistory.Saver) { InputEditHistory(text) }
    // An unrelated recomposition can arrive before the model publishes the native edit.
    // Only a new model value may replace the input; unchanged echoes preserve IME/history.
    var previousModel by remember(history) { mutableStateOf(text) }
    SideEffect { if (sharedHistory == null && previousModel != text) { previousModel = text; history.external(text) } }
    LaunchedEffect(history) {
        snapshotFlow { history.value }.collect { if (acceptsInput()) history.observe() }
    }
    val focus=remember { FocusRequester() }
    var panel by rememberSaveable { mutableStateOf("") }
    var restoreFocus by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var reopen by remember { mutableStateOf(false) }
    var dismissed by remember { mutableIntStateOf(0) }
    fun dismiss() { restoreFocus=true;closing=true;panel="" }
    LaunchedEffect(dismissed) {
        if(dismissed>0) {
            // WindowDialog calls onDismissFinished before Compose removes its Android window.
            // Restore the input owner only after that window has been detached and laid out.
            withFrameNanos { };withFrameNanos { }
            closing=false
            if(reopen && acceptsInput()){reopen=false;restoreFocus=false;panel="tools"}
            else if(restoreFocus && panel.isEmpty() && acceptsInput()){restoreFocus=false;runCatching{focus.requestFocus()}}
        }
    }
    val clipboard=LocalClipboardManager.current
    var continuousInsert by rememberSaveable { mutableStateOf(false) }
    fun changed() { if (acceptsInput()) change(history.value.text) }
    fun insert(value: String) {
        if (acceptsInput()) {
            history.insert(value)
            changed()
            if (!continuousInsert) dismiss()
        }
    }
    // Browsing and search can coexist during exit. Only the current endpoint may own
    // the editable buffer; an outgoing IME selection must not mutate shared history.
    val fieldState = if (sharedHistory == null || acceptsInput()) history.state else {
        val snapshot = remember(history) { androidx.compose.foundation.text.input.TextFieldState(history.value.text, history.value.selection) }
        SideEffect { snapshot.replaceExternalText(text) }
        snapshot
    }
    HukoriLabelledInputLayout(label = label, trailingWidth = 60.dp,
        modifier = Modifier.fillMaxWidth()
            .padding(bottom = if (LocalFormLayoutOwnsSpacing.current) 0.dp else 6.dp)) { geometry ->
        HukoriTextField(state = fieldState, acceptsUserInput = ::acceptsInput, onUserTextChange = { next ->
            // Synchronous model publication is separate from native selection/history observation.
            if (acceptsInput()) change(next)
        }, modifier = Modifier.fillMaxWidth().formContent(FormContentKind.FIELD).focusRequester(focus).testTag("reference_input_$label").semantics { this[FormGeometryKey]="field" },
            label=label,singleLine=!multiline,keyboardOptions=keyboardOptions,geometry=geometry,trailingIcon={
                IconButton(onClick={if(acceptsInput()) {if(closing)reopen=true else panel="tools"}},modifier=Modifier.padding(start=4.dp,end=8.dp).size(48.dp).testTag("input_tools_$label"), backgroundColor=androidx.compose.ui.graphics.Color.Transparent) {
                    Icon(controlIcon("material:TextFields"),"输入工具",Modifier.size(22.dp))
                }
            })
    }
    var retained by remember { mutableStateOf("tools") }
    if(panel.isNotEmpty()) retained=panel
    val shown=panel.ifEmpty { retained }
    FormDialog(show=acceptsInput() && panel.isNotEmpty(), modifier=Modifier.testTag("reference_tools_dialog"),
        onDismissRequest=::dismiss, onDismissFinished={dismissed++}) {
        ReferenceToolsContent(
            editor = editor,
            category = shown,
            active = acceptsInput() && panel.isNotEmpty(),
            select = { panel = it },
            dismiss = ::dismiss,
            canUndo = history.canBack,
            canRedo = history.canForward,
            undo = { history.back(); changed() },
            redo = { history.forward(); changed() },
            paste = { clipboard.getText()?.text?.let(::insert) },
            insert = ::insert,
            previewText = history.value.text,
            continuousInsert = continuousInsert,
            onContinuousInsertChange = { continuousInsert = it },
        )
    }
}

/** A transparent stack is layout, not a shared painted outline. */
internal enum class PreferenceContainer { NONE, TRANSPARENT, OUTLINED }
internal val LocalPreferenceContainer = staticCompositionLocalOf { PreferenceContainer.NONE }
internal val PreferenceContourKey = androidx.compose.ui.semantics.SemanticsPropertyKey<String>("HukoriPreferenceContour")

/** Also used by plain click/arrow rows which do not go through CapabilityChoice. */
@Composable internal fun Modifier.formPreferenceInteraction(
    container: PreferenceContainer = LocalPreferenceContainer.current,
): Modifier =
    if(container == PreferenceContainer.OUTLINED) this
    else formContent(FormContentKind.TRANSPARENT_PREFERENCE).hukoriRoundedInteraction().semantics { this[PreferenceContourKey] = "row" }

@Composable internal fun PreferenceSurface(content: @Composable () -> Unit) {
    when(LocalPreferenceContainer.current) {
        PreferenceContainer.OUTLINED -> content()
        PreferenceContainer.TRANSPARENT -> Box(Modifier.fillMaxWidth().formPreferenceInteraction()) { content() }
        PreferenceContainer.NONE -> FormPreferences { PreferenceSurface(content) }
    }
}

@Composable internal fun FormPreferences(modifier:Modifier=Modifier,outlined:Boolean = !LocalFormWindow.current && !LocalDialogDescription.current,content: @Composable ColumnScope.() -> Unit) {
    if(LocalPreferenceContainer.current == PreferenceContainer.OUTLINED) {
        Column(modifier.fillMaxWidth(),content=content)
    } else if(outlined) {
        CompositionLocalProvider(LocalPreferenceContainer provides PreferenceContainer.OUTLINED) {
            Card(modifier.fillMaxWidth().padding(bottom=if(LocalFormLayoutOwnsSpacing.current)0.dp else 6.dp).formContent(FormContentKind.OUTLINED_PREFERENCE).semantics {
                this[FormGeometryKey]="preferences"; this[PreferenceContourKey]="surface"
            },content=content)
        }
    } else {
        CompositionLocalProvider(LocalPreferenceContainer provides PreferenceContainer.TRANSPARENT) {
            Column(modifier.fillMaxWidth().formContent(FormContentKind.TRANSPARENT_PREFERENCE).semantics {
                this[FormGeometryKey]="preferences"; this[PreferenceContourKey]="transparent"
            },content=content)
        }
    }
}
