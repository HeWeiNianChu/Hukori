package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.LocalHukoriContentActive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.data.builtinNativeEditorFragment
import com.hewei.hukori.data.fragment
import com.hewei.hukori.model.*
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*

internal enum class NodePresentation { CODE, PAGE, SHEET }

/** Inspect a pinned built-in without changing its draft or unwrapping custom components. */
internal fun builtinApplicationTriggerTemplate(value: NodeFragment, definition: CapabilityDefinition?): TriggerSpec? =
    definition?.takeIf { it.builtin && it.key == value.trigger?.component?.key && it.parameters.isEmpty() }
        ?.trigger?.takeIf { it.provider in ApplicationTriggers.ids }


// These providers already own native fields; fixed references have no component parameters.
private val nativeFieldTriggerProviders = StateTriggers.ids + DeviceTriggers.ids + ScreenTriggers.ids +
    TimeTriggers.ids + setOf(ScreenshotTriggers.ID, Providers.AUTHENTICATION, Providers.CREDENTIAL,
        Providers.BROADCAST, Providers.SETTING, ScreenContent.WATCH)

/** Only parameter-free built-ins expose these native configuration fields. */
internal fun builtinFilteredTriggerTemplate(value: NodeFragment, definition: CapabilityDefinition?): TriggerSpec? =
    definition?.takeIf { it.builtin && it.key == value.trigger?.component?.key && it.parameters.isEmpty() }
        ?.trigger?.takeIf { it.provider in nativeFieldTriggerProviders }

/** The reference and its first edited native value share the same field call site. */
internal fun nativeFieldEditorSpec(fragment: NodeFragment, definition: CapabilityDefinition?): TriggerSpec? =
    if (fragment.component == null) fragment.trigger?.spec?.takeIf { it.provider in nativeFieldTriggerProviders }
    else builtinFilteredTriggerTemplate(fragment, definition)

/** Keep the complete Method Hook editor exclusive to native or exact parameter-free built-ins. */
internal fun hookEditorSpec(fragment: NodeFragment, definition: CapabilityDefinition? =
    fragment.component?.let { BuiltinCapabilities.find(it.id, it.version) }): TriggerSpec? {
    val trigger = fragment.trigger ?: return null
    val reference = trigger.component
    val spec = if (reference == null) trigger.spec else definition?.takeIf {
        it.builtin && it.key == reference.key && it.parameters.isEmpty()
    }?.trigger
    return spec?.takeIf { it.provider == Providers.HOOK }
}

/** Resolve only the exact built-in version; opening an editor must not mutate its draft. */
internal fun fileMediaEditorSpec(fragment: NodeFragment): TriggerSpec? {
    val trigger = fragment.trigger ?: return null
    val reference = trigger.component
    val spec = if (reference == null) trigger.spec else {
        BuiltinCapabilities.find(reference.id, reference.version)?.trigger
    }
    return spec?.takeIf { it.provider in FileMediaTriggers.ids }
}
private fun dedicatedControlFields(definition:CapabilityDefinition):Boolean {
    // Custom templates keep all declared parameters and their labels/defaults. Their
    // descendants belong to the definition, not to this command's private node draft.
    if(!definition.builtin) return false
    val required=when(definition.script?.provider) {
        ControlCapabilities.STOP -> setOf("scope")
        ControlCapabilities.WAIT -> setOf("spec")
        ControlCapabilities.RULE_ENABLED -> setOf("ruleId","state")
        WallpaperAction.PROVIDER -> setOf("image","target")
        else -> return false
    }
    return definition.parameters.map { it.key }.toSet().containsAll(required)
}
/** Render declared defaults without turning the unset sentinel into a literal text value.
 * Instance arguments remain on the original reference and keep their normal precedence.
 * This preview is never written back merely by opening the editor.
 */
internal fun controlEditorNode(node: ScriptNode, definition: CapabilityDefinition): ScriptNode {
    require(dedicatedControlFields(definition) && node.component?.key == definition.key)
    val body = requireNotNull(definition.script)
    val defaults = definition.parameters.filter { it.defaultValue != JsonNull }.associate { it.key to it.defaultValue }
    return node.copy(provider = body.provider, configuration = body.configuration + node.configuration,
        boundParameters = defaults + body.boundParameters + node.boundParameters)
}

internal fun nodePresentation(fragment: NodeFragment, definition: CapabilityDefinition?): NodePresentation {
    builtinNativeEditorFragment(fragment)?.let { return nodePresentation(it, null) }
    if (hookEditorSpec(fragment, definition) != null) return NodePresentation.PAGE
    (builtinApplicationTriggerTemplate(fragment, definition) ?: builtinFilteredTriggerTemplate(fragment, definition))?.let { spec ->
        return nodePresentation(fragment.copy(trigger = requireNotNull(fragment.trigger).copy(spec = spec, component = null)), null)
    }
    val fileMediaProvider=fragment.trigger?.spec?.provider?.takeIf { it in FileMediaTriggers.ids } ?: definition?.trigger?.provider?.takeIf { it in FileMediaTriggers.ids }
    if(fileMediaProvider!=null && (fragment.component==null || definition?.builtin==true))return if(fileMediaProvider==FileMediaTriggers.SCREEN_RECORD)NodePresentation.SHEET else NodePresentation.PAGE
    val externalProvider=fragment.trigger?.spec?.provider?.takeIf { it in ExternalTriggers.ids } ?: definition?.trigger?.provider?.takeIf { it in ExternalTriggers.ids }
    if(externalProvider!=null && (fragment.component==null || definition?.builtin==true))return NodePresentation.PAGE
    if(fragment.component == null && fragment.trigger?.spec?.provider in TelephonyTriggers.ids ||
        definition?.builtin == true && definition.trigger?.provider in TelephonyTriggers.ids) return NodePresentation.PAGE
    if(fragment.trigger?.let(KeyTriggers::providerOf)==KeyTriggers.SINGLE || definition?.trigger?.provider==KeyTriggers.SINGLE)return NodePresentation.PAGE
    if(fragment.trigger?.spec?.provider in setOf(KeyTriggers.CHORD,KeyTriggers.SEQUENCE) || definition?.trigger?.provider in setOf(KeyTriggers.CHORD,KeyTriggers.SEQUENCE)) return NodePresentation.PAGE
    if(fragment.node?.provider == InputActions.EDIT_FOCUSED || definition?.script?.provider == InputActions.EDIT_FOCUSED) return NodePresentation.SHEET
    if(fragment.node?.provider == KeyChordAction.PROVIDER || definition?.script?.provider == KeyChordAction.PROVIDER) return NodePresentation.PAGE
    if(fragment.node?.provider == AppInfoAction.PROVIDER || definition?.script?.provider == AppInfoAction.PROVIDER) return NodePresentation.PAGE
    if(fragment.node?.provider in ScreenToolActions.providers || definition?.script?.provider in ScreenToolActions.providers) return NodePresentation.PAGE
    if(fragment.node?.provider in HukoriNetworkActions.providers || definition?.script?.provider in HukoriNetworkActions.providers) return NodePresentation.PAGE
    val gesture = if (fragment.component == null) fragment.node?.provider?.takeIf { it in GestureCapabilities.providers }
        else definition?.takeIf(GestureCapabilities::standardFields)?.script?.provider?.takeIf { it in GestureCapabilities.providers }
    if(gesture!=null)return if(gesture==GestureCapabilities.PLAY)NodePresentation.PAGE else NodePresentation.SHEET
    if(fragment.node?.provider in InputActions.providers || definition?.script?.provider in InputActions.providers) return NodePresentation.PAGE
    if(fragment.node?.let { ExecutionDomains.providerOf(it) in ExecutionDomains.providers } == true || definition?.script?.provider in ExecutionDomains.providers) return NodePresentation.PAGE
    if(fragment.node?.provider in FlowCapabilities.providers || definition?.script?.provider in FlowCapabilities.providers) return NodePresentation.PAGE
    // Description/member inputs can be multiline; native nodes use the same spacious
    // page as the matching built-in component. Custom components retain their own fields.
    if(fragment.component==null && fragment.node?.provider in setOf(ApplicationSetCapabilities.CREATE,
        ApplicationSetCapabilities.ADD,ApplicationSetCapabilities.REMOVE)) return NodePresentation.PAGE
    if(fragment.component==null && fragment.node?.provider in setOf(ControlCapabilities.WAIT, WallpaperAction.PROVIDER) ||
        definition?.let { dedicatedControlFields(it) && it.script?.provider in setOf(ControlCapabilities.WAIT, WallpaperAction.PROVIDER) }==true) return NodePresentation.PAGE
    if(fragment.node?.provider == ScreenshotAction.PROVIDER || definition?.script?.provider == ScreenshotAction.PROVIDER) return NodePresentation.PAGE
    if(fragment.node?.provider == SqlCapability.PROVIDER || definition?.script?.provider == SqlCapability.PROVIDER) return NodePresentation.PAGE
    if(fragment.node?.provider in DialogCapabilities.providers || definition?.script?.provider in DialogCapabilities.providers) return NodePresentation.PAGE
    if(fragment.node?.provider in ScreenContent.nodes || fragment.trigger?.spec?.provider == ScreenContent.WATCH || definition?.script?.provider in ScreenContent.nodes || definition?.trigger?.provider == ScreenContent.WATCH) return NodePresentation.PAGE
    val provider = fragment.node?.provider?.takeIf(String::isNotBlank) ?: definition?.script?.provider.orEmpty()
    if(provider in SystemControls.providers) return if(provider in SystemControls.pages) NodePresentation.PAGE else NodePresentation.SHEET
    if(provider in ConnectivityCapabilities.providers) return if(provider in ConnectivityCapabilities.connections) NodePresentation.PAGE else NodePresentation.SHEET
    if(InputReferences.variableProvider(provider)) {
        val complex=if(provider.startsWith("dictionary.")) setOf("create","set","setEntry","compareEntry") else setOf("create","set","update","compare")
        return if(provider.substringAfterLast('.') in complex) NodePresentation.PAGE else NodePresentation.SHEET
    }
    if(fragment.component != null) return if (definition == null || definition.parameters.size > 4 || definition.parameters.any { it.multiline || (it.defaultValue as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty().length > 128 }) NodePresentation.PAGE else NodePresentation.SHEET
    fragment.node?.let { node ->
        if(node.provider.isEmpty()) return NodePresentation.CODE
        return if(node.provider == DeviceCapabilities.TOUCH_MATCH || VariableCapabilities.definition(node.provider)?.parameters?.any { it.multiline } == true) NodePresentation.PAGE else NodePresentation.SHEET
    }
    return if(fragment.trigger!!.spec.provider in setOf(TimeTriggers.RANDOM, TimeTriggers.PERIOD, ApplicationTriggers.ACTIVITY, ApplicationTriggers.PROCESS,
        ApplicationTriggers.NOTIFICATION, StateTriggers.WIFI_CONNECTION, StateTriggers.BLUETOOTH_CONNECTION,
        DeviceTriggers.CLIPBOARD, DeviceTriggers.USB, ScreenTriggers.HEADSET, Providers.HOOK, Providers.BROADCAST, Providers.SETTING)) NodePresentation.PAGE else NodePresentation.SHEET
}

@Composable internal fun DiscardNodeDialog(show: Boolean, keep: () -> Unit, discard: () -> Unit) =
    DiscardNodeDialog(show = show, keep = keep, save = null, window = false, discard = discard)

@Composable internal fun DiscardNodeDialog(
    show: Boolean,
    keep: () -> Unit,
    save: (() -> Unit)?,
    window: Boolean = false,
    discard: () -> Unit,
) {
    // This decision belongs to the current editor and must survive root dropdown/navigation cleanup.
    val action = com.hewei.hukori.ui.design.rememberPopupAction(show)
    val currentAction by rememberUpdatedState(action)
    val active by rememberUpdatedState(show && LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun choose(callback: () -> Unit) { if(alive && active && currentAction === action) action.execute(callback) }
    val body: @Composable () -> Unit = {
        if (save != null) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    com.hewei.hukori.ui.design.HukoriDialogButton("放弃", { choose(discard) }, Modifier.weight(1f).testTag("node_discard_confirm"), destructive = true)
                    com.hewei.hukori.ui.design.HukoriDialogButton("保存", { choose(save) }, Modifier.weight(1f).testTag("node_discard_save"), primary = true)
                }
                com.hewei.hukori.ui.design.HukoriDialogButton("继续编辑", { choose(keep) }, Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                com.hewei.hukori.ui.design.HukoriDialogButton("放弃修改", { choose(discard) }, Modifier.weight(1f).testTag("node_discard_confirm"), destructive = true)
                com.hewei.hukori.ui.design.HukoriDialogButton("继续编辑", { choose(keep) }, Modifier.weight(1f), primary = true)
            }
        }
    }
    val dialogTitle = if (save != null) "保存更改？" else "放弃修改？"
    if (window) {
        FormDialog(show = show, title = dialogTitle, summary = "本次修改尚未保存。", onDismissRequest = { choose(keep) }, onDismissFinished = action::finish) { body() }
    } else {
        FormOverlayDialog(show = show, title = dialogTitle, summary = "本次修改尚未保存。", onDismissRequest = { choose(keep) }, onDismissFinished = action::finish, renderInRootScaffold = false) { body() }
    }
}

@Composable internal fun NodeConfigurationContent(vm: HukoriViewModel, edit: NodeEditSession, acceptsInput: () -> Boolean, includeMatches: Boolean = true) {
    val openPicker = rememberNodeApplicationPicker(edit, acceptsInput)
    CompositionLocalProvider(LocalNodeEditKey provides edit.key, LocalOpenApplicationPicker provides openPicker) { FormBlocks {
    val rule by edit.child.working.collectAsState()
    val value = rule.let { edit.value }
    fun updateValue(next:NodeFragment){if(acceptsInput())edit.update(next)}
    val ref = value.component
    var definition by remember(ref?.key) { mutableStateOf(ref?.let(vm.repo::cachedCapability)) }
    var error by remember(ref?.key) { mutableStateOf("") }
    LaunchedEffect(ref?.key) { if(ref != null) try { definition = withContext(Dispatchers.IO) { vm.repo.capability(ref) } }
        catch(cancelled: CancellationException) { throw cancelled }
        catch(e: Exception) { if(currentCoroutineContext().isActive) error = e.message ?: "组件读取失败" } }
    com.hewei.hukori.ui.design.HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage){HintText(error,true)}
    val nativeFieldSpec = nativeFieldEditorSpec(value, definition)
    val fieldSpec = fileMediaEditorSpec(value) ?: nativeFieldSpec
    if(fieldSpec != null) {
        // First edits must keep the same TriggerFields call site, including focused inputs.
        // Looking up the fixed template is read-only; only edits materialize the child draft.
        val description = if (fieldSpec.provider == ScreenContent.WATCH)
            ScreenContent.definitions.single { it.trigger?.provider == ScreenContent.WATCH }.description else null
        TriggerFields(fieldSpec, includeMatches, vm = vm, edit = edit, description = description) { spec ->
            updateValue(value.copy(trigger = requireNotNull(value.trigger).copy(spec = spec, component = null)))
        }
    } else if(ref != null) {
        definition?.let { d ->
            // Only root-adjacent help belongs to the same surface. Descriptions
            // separated by controls, errors or a collapsible section stay in place.
            val groupedDescription = when {
                d.builtin && d.trigger?.provider in setOf(VariableTriggers.ID, NfcTriggers.ID, ScreenContent.WATCH) -> d.description
                d.script?.provider in GestureCapabilities.providers && GestureCapabilities.standardFields(d) -> d.description
                d.script?.provider in HukoriNetworkActions.providers -> d.description
                d.script?.provider == ScreenContent.MATCH -> d.description
                d.script?.provider in setOf("variable.global.names", "variable.command.names") && d.parameters.isEmpty() -> d.description
                else -> null
            }
            val update: (Map<String, kotlinx.serialization.json.JsonElement>) -> Unit = { arguments ->
                updateValue(value.copy(trigger = value.trigger?.copy(component = ref.copy(arguments = arguments)), node = value.node?.copy(component = ref.copy(arguments = arguments))))
            }
            if(d.builtin && (d.trigger?.provider in TelephonyTriggers.ids || d.trigger?.provider in ExternalTriggers.ids || d.trigger?.provider in setOf(TouchIdleTriggers.ID,VariableTriggers.ID,NfcTriggers.ID) || (builtinApplicationTriggerTemplate(value, d) ?: builtinFilteredTriggerTemplate(value, d)) != null)) {
                // A pinned built-in reference has no component parameters. Editing materializes
                // its native spec only in this child draft; cancel still preserves the reference.
                TriggerFields(requireNotNull(d.trigger),vm=vm,edit=edit,description=groupedDescription) { spec ->
                    updateValue(value.copy(trigger = requireNotNull(value.trigger).copy(spec = spec, component = null)))
                }
            } else if(d.trigger?.provider in KeyTriggers.ids && d.parameters.any{it.key=="keySpec"}) {
                val trigger=requireNotNull(value.trigger).copy(spec=requireNotNull(d.trigger))
                KeyTriggerFields(vm,edit,trigger){next->updateValue(value.copy(trigger=next))}
            }
            else if(d.script?.provider in GestureCapabilities.providers && GestureCapabilities.standardFields(d)) GestureFields(vm,requireNotNull(d.script).provider,d.parameters.associate { it.key to it.defaultValue } + ref.arguments,description=groupedDescription,change=update)
            else if(d.script?.provider in InputActions.providers) {
                InputActionFields(vm,edit,requireNotNull(d.script).provider,ref.arguments,update)
                EditorField("输出变量名（留空为 inputResult）",value.node?.outputKey.orEmpty()) { key ->
                    updateValue(value.copy(node=value.node?.copy(outputKey=key)))
                }
            }
            else if(d.script?.provider == KeyChordAction.PROVIDER) KeyChordActionFields(vm, requireNotNull(value.node), d) { next -> updateValue(value.copy(node = next)) }
            else if(d.script?.provider == AppInfoAction.PROVIDER) AppInfoActionFields(requireNotNull(value.node), d) { next -> updateValue(value.copy(node = next)) }
            else if(d.script?.provider in ScreenToolActions.providers) ScreenToolActionFields(vm, requireNotNull(value.node), d) { next -> updateValue(value.copy(node = next)) }
            else if(d.script?.provider in DialogCapabilities.providers) DialogActionFields(vm, requireNotNull(d.script).copy(id=value.node?.id ?: requireNotNull(d.script).id,boundParameters=ref.arguments,outputKey=value.node?.outputKey.orEmpty()),change={ next ->
                updateValue(value.copy(node=value.node?.copy(outputKey=next.outputKey,component=ref.copy(arguments=next.configuration+next.boundParameters))))
            })
            else if(d.script?.provider in HukoriNetworkActions.providers) NetworkActionFields(vm,requireNotNull(d.script).copy(id=value.node?.id ?: d.script!!.id,boundParameters=ref.arguments,outputKey=value.node?.outputKey.orEmpty()),description=groupedDescription) { next ->
                updateValue(value.copy(node=value.node?.copy(outputKey=next.outputKey,component=ref.copy(arguments=next.configuration+next.boundParameters))))
            }
            else if(d.script?.provider in NotificationSpecs.publishers) NotificationFields(vm,requireNotNull(d.script).copy(id=value.node?.id ?: d.script!!.id,boundParameters=ref.arguments)) { next->update(next.configuration+next.boundParameters) }
            else if(d.script?.provider == ScreenshotAction.PROVIDER) ScreenshotActionFields(vm,requireNotNull(d.script).copy(
                id=value.node?.id ?: d.script!!.id,boundParameters=ref.arguments)) { next -> update(next.configuration+next.boundParameters) }
            else if(d.script?.provider in ShortcutCapabilities.providers) ShortcutFields(edit,ref.arguments)
            else if(dedicatedControlFields(d) && d.script?.provider in ControlCapabilities.providers) ControlCapabilityFields(vm, controlEditorNode(requireNotNull(value.node), d)) { next ->
                updateValue(value.copy(node=next.copy(provider=value.node!!.provider,configuration=value.node!!.configuration,boundParameters=value.node!!.boundParameters)))
            }
            else if(dedicatedControlFields(d) && d.script?.provider == WallpaperAction.PROVIDER) WallpaperActionFields(vm, controlEditorNode(requireNotNull(value.node), d)) { next ->
                updateValue(value.copy(node=next.copy(provider=value.node!!.provider,configuration=value.node!!.configuration,boundParameters=value.node!!.boundParameters)))
            }
            else if(d.script?.provider == SqlCapability.PROVIDER) SqlActionFields(ref.arguments, update)
            else if(d.script?.provider in ScreenContent.nodes) {
                ScreenContentFields(d.script!!.provider, ref.arguments, description=groupedDescription, change=update)
                if(d.script!!.provider==ScreenContent.READ) EditorField("输出变量名（留空为 result）",value.node?.outputKey.orEmpty()) {key->updateValue(value.copy(node=value.node?.copy(outputKey=key)))}
            }
            else if(d.script?.provider in ApplicationSetCapabilities.providers) ApplicationSetFields(vm,edit.key,d.script!!.provider,ref.arguments,update)
            else if(d.script?.provider in SystemBars.providers) {
                val original = requireNotNull(value.node)
                val body = requireNotNull(d.script)
                val normalized = SystemBars.normalize(original.copy(provider=body.provider,
                    configuration=SystemBars.instanceConfiguration(original,body),boundParameters=ref.arguments))
                val fields = (normalized.configuration - SystemBars.LAYOUT_VERSION) + normalized.boundParameters
                val updateBars: (Map<String, kotlinx.serialization.json.JsonElement>) -> Unit = { next ->
                    updateValue(value.copy(node=original.copy(configuration=original.configuration +
                        normalized.configuration.filterKeys { it == SystemBars.LAYOUT_VERSION },
                        component=ref.copy(arguments=next - SystemBars.LAYOUT_VERSION))))
                }
                if(d.builtin) SystemBarFields(vm,body.provider,fields,updateBars)
                else ParameterInputs(d.parameters, normalized.boundParameters, change = updateBars)
            }
            else if(d.script?.provider in SensorCapabilities.providers) SensorCapabilityFields(d.script!!.provider,ref.arguments,update)
            else if(d.script?.provider in ApplicationServices.intentActions) ApplicationIntentFields(vm,requireNotNull(value.node)) { updateValue(value.copy(node=it)) }
            else if(d.script?.provider in SystemControls.providers) SystemControlFields(vm,d.script!!.provider,ref.arguments,update)
            else if(d.script?.provider in ConnectivityCapabilities.providers) ConnectivityCapabilityFields(d.script!!.provider, ref.arguments, update)
            else if(d.script?.provider in DeviceCapabilities.providers) DeviceCapabilityFields(vm, d.script!!.provider, d.parameters, ref.arguments, update)
            else if(d.script?.provider in VariableCapabilities.providers) VariableCapabilityFields(vm, rule, d.script!!.provider, d.parameters, ref.arguments, description=groupedDescription, change=update)
            else ParameterInputs(d.parameters, ref.arguments, change = update)
            if(groupedDescription == null && d.description.isNotBlank() && !dedicatedControlFields(d) && d.script?.provider !in ConnectivityCapabilities.providers + SystemControls.providers && d.trigger?.provider !in KeyTriggers.ids &&
                !(d.builtin && (d.trigger?.provider in TelephonyTriggers.ids || d.trigger?.provider == TouchIdleTriggers.ID || (builtinApplicationTriggerTemplate(value, d) ?: builtinFilteredTriggerTemplate(value, d)) != null))) HintText(d.description)
        } ?: Box(Modifier.fillMaxWidth().height(48.dp)) { InfiniteProgressIndicator() }
    } else if(value.trigger?.spec?.provider in KeyTriggers.ids) KeyTriggerFields(vm,edit,requireNotNull(value.trigger)) {next->updateValue(value.copy(trigger=next))}
    else if(value.trigger != null) value.trigger.let { trigger -> TriggerFields(trigger!!.spec, includeMatches,vm=vm,edit=edit) { updateValue(value.copy(trigger = trigger.copy(spec = it))) } }
    else value.node?.let { node ->
        if(node.provider in GestureCapabilities.providers) GestureFields(vm,node.provider,node.configuration){updateValue(value.copy(node=node.copy(configuration=it)))}
        else if(node.provider in InputActions.providers) {
            InputActionFields(vm,edit,node.provider,node.configuration){updateValue(value.copy(node=node.copy(configuration=it)))}
            EditorField("输出变量名（留空为 inputResult）",node.outputKey){key->updateValue(value.copy(node=node.copy(outputKey=key)))}
        }
        else if(node.provider == KeyChordAction.PROVIDER) KeyChordActionFields(vm, node) { updateValue(value.copy(node = it)) }
        else if(node.provider == AppInfoAction.PROVIDER) AppInfoActionFields(node) { updateValue(value.copy(node = it)) }
        else if(node.provider in ScreenToolActions.providers) ScreenToolActionFields(vm, node) { updateValue(value.copy(node = it)) }
        else if(node.provider in ControlCapabilities.providers) ControlCapabilityFields(vm,node) { updateValue(value.copy(node=it)) }
        else if(node.provider == WallpaperAction.PROVIDER) WallpaperActionFields(vm,node) { updateValue(value.copy(node=it)) }
        else if(node.provider in HukoriNetworkActions.providers) NetworkActionFields(vm,node) { updateValue(value.copy(node=it)) }
        else if(node.provider in FlowCapabilities.providers) FlowOverview(vm,edit,node)
        else if(node.provider in NotificationSpecs.publishers) NotificationFields(vm,node) { updateValue(value.copy(node=it)) }
        else if(node.provider in DialogCapabilities.providers) DialogActionFields(vm,node,change={ updateValue(value.copy(node=it)) })
        else if(node.provider in ScreenContent.nodes) {
            ScreenContentFields(node.provider,node.configuration) { updateValue(value.copy(node = node.copy(configuration = it))) }
            if(node.provider==ScreenContent.READ) EditorField("输出变量名（留空为 result）",node.outputKey) {key->updateValue(value.copy(node=node.copy(outputKey=key)))}
        }
        else if(node.provider == ScreenshotAction.PROVIDER) ScreenshotActionFields(vm,node) { updateValue(value.copy(node=it)) }
        else if(node.provider in ShortcutCapabilities.providers) ShortcutFields(edit,node.configuration+node.boundParameters)
        else if(node.provider == TriggerTags.CONDITION) ParameterInputs(TriggerTags.definition.parameters,node.configuration+node.boundParameters) { updateValue(value.copy(node=node.copy(configuration=it,boundParameters=emptyMap()))) }
        else if(node.provider == SqlCapability.PROVIDER) SqlActionFields(node.configuration) { updateValue(value.copy(node=node.copy(configuration=it))) }
        else if(node.provider == ToastCapability.SHOW) ToastFields(node) { updateValue(value.copy(node = it)) }
        else if(node.provider in ApplicationSetCapabilities.providers) ApplicationSetFields(vm,edit.key,node.provider,node.configuration+node.boundParameters) {
            updateValue(value.copy(node=node.copy(configuration=it,boundParameters=emptyMap())))
        }
        else if(node.provider in SystemBars.providers) {
            val normalized = SystemBars.normalize(node)
            SystemBarFields(vm,node.provider,normalized.configuration) { updateValue(value.copy(node=normalized.copy(configuration=it))) }
        }
        else if(node.provider in ApplicationServices.intentActions) ApplicationIntentFields(vm,node) { updateValue(value.copy(node=it)) }
        else if (node.provider in DeviceAppControls.providers) DeviceAppControlFields(node.provider, node.configuration + node.boundParameters) {
            updateValue(value.copy(node = node.copy(configuration = it, boundParameters = emptyMap())))
        }
        else if(node.provider in SystemStateCapabilities.providers) SystemStateFields(node.provider,node.configuration + node.boundParameters) { updateValue(value.copy(node=node.copy(configuration=it,boundParameters=emptyMap()))) }
        else if(node.provider in StateConditions.providers) StateConditionFields(node.provider,node.configuration + node.boundParameters) { updateValue(value.copy(node=node.copy(configuration=it,boundParameters=emptyMap()))) }
        else if(node.provider in SensorCapabilities.providers) SensorCapabilityFields(node.provider,node.configuration + node.boundParameters) { updateValue(value.copy(node=node.copy(configuration=it,boundParameters=emptyMap()))) }
        else if(node.provider in SystemControls.providers) {
            val parameters = if(node.provider in ContentCommandCapabilities.providers) node.configuration + node.boundParameters else node.configuration
            SystemControlFields(vm,node.provider,parameters) {
                updateValue(value.copy(node=if(node.provider in ContentCommandCapabilities.providers) node.copy(configuration=it,boundParameters=emptyMap()) else node.copy(configuration=it)))
            }
        }
        else if(node.provider in ConnectivityCapabilities.providers) ConnectivityCapabilityFields(node.provider, node.configuration) { updateValue(value.copy(node = node.copy(configuration = it))) }
        else DeviceCapabilities.definition(node.provider)?.let { d ->
            DeviceCapabilityFields(vm, node.provider, d.parameters, node.configuration) { updateValue(value.copy(node = node.copy(configuration = it))) }
        } ?: VariableCapabilities.definition(node.provider)?.let { d ->
            VariableCapabilityFields(vm, rule, node.provider, d.parameters, node.configuration) { updateValue(value.copy(node = node.copy(configuration = it))) }
        } ?: HintText("此能力没有可编辑的参数")
    }
}
}
}

@Composable internal fun NodeConfigurationSheet(vm: HukoriViewModel, edit: NodeEditSession?, visible: Boolean = true,
    childOwnsInput: Boolean = false,
    onDismissFinished: () -> Unit = {}, callbackObserver: ((cancel: () -> Unit, confirm: () -> Unit) -> Unit)? = null,
    modifier: Modifier = Modifier, closed: (Boolean) -> Unit) {
    if(edit == null) return
    key(edit.key) {
    val observed by edit.child.working.collectAsState()
    val fragment = observed.fragment(edit.kind, edit.id) ?: return
    val definition = fragment.component?.let(vm.repo::cachedCapability)
    val stateProvider = if (fragment.component != null) definition?.script?.provider else fragment.node?.provider
    // An edited state predicate gets a fresh save error; inline validation owns its current input error.
    val errorInput = fragment.takeIf { stateProvider in StateConditions.providers || stateProvider in SystemStateCapabilities.providers }
    var error by remember(edit.key, errorInput) { mutableStateOf("") }
    val saveError = error.takeUnless { it.isNotEmpty() && (it == stateConditionValidationMessage(fragment, definition) || it == systemStateValidationMessage(fragment, definition)) }.orEmpty()
    val scope = rememberCoroutineScope()
    val recovery by edit.child.recovery.collectAsState()
    val editorActions = rememberNodeEditorActions(edit, enabled = visible, onFinished = closed, onError = { error = it })
    val busy = editorActions.busy
    val cancelSheet: () -> Unit = { editorActions.finish(false) }
    val saveSheet: () -> Unit = { editorActions.finish(true) }
    // Replay the actual guarded callbacks without invoking disposed Compose semantics.
    callbackObserver?.let { observer -> SideEffect { observer(cancelSheet, saveSheet) } }
    val running by vm.executions.running.collectAsState()
    val records by vm.executions.records.collectAsState()
    var lastTestAt by remember(edit.key) { mutableLongStateOf(0L) }
    var dismissedTestId by remember(edit.key) { mutableStateOf("") }
    val testRuleId = observed.id
    val isTesting = running[testRuleId] != null
    val testableNode = fragment.node?.takeIf { edit.kind in setOf(CapabilityKind.CONDITION, CapabilityKind.ACTION) }
    val testRecord = remember(records, testRuleId, lastTestAt, dismissedTestId) {
        if (lastTestAt <= 0L) null
        else records.firstOrNull {
            it.ruleId == testRuleId && it.startedAt >= lastTestAt - 2000L && it.status != RunStatus.RUNNING && it.id != dismissedTestId
        }
    }
    RecoveryDialog(recovery != null && visible, { if(editorActions.acceptsInput) scope.launch { edit.restoreRecovery() } }, { if(editorActions.acceptsInput) scope.launch { edit.child.declineRecovery() } }, recovery = recovery)
    FormDialog(scrollHeader=true, handoffInput = childOwnsInput && !visible, show = visible && !edit.closed, modifier=modifier.testTag("node_configuration_dialog"), title = nodeTitle(edit.value, vm), onDismissRequest = cancelSheet, onDismissFinished = onDismissFinished) {
        NodeInputScope(vm,edit) {
        FormDialogBody(modifier=Modifier.testTag("node_configuration_sheet"), actions={
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (testableNode != null) {
                    com.hewei.hukori.ui.design.HukoriDialogButton(
                        text = if (isTesting) "停止试运行" else if (edit.kind == CapabilityKind.CONDITION) "测试条件" else "试运行",
                        onClick = {
                            if (isTesting) {
                                vm.executions.cancelRule(testRuleId)
                            } else {
                                dismissedTestId = ""
                                lastTestAt = System.currentTimeMillis()
                                val snap = observed.copy(name = observed.name.ifBlank { "未命名测试指令" })
                                    .singleNodeSnapshot(edit.kind, testableNode)
                                vm.executions.run(snap, actionsOnly = edit.kind == CapabilityKind.ACTION)
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("node_sheet_test_run"),
                        enabled = !busy,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    com.hewei.hukori.ui.design.HukoriDialogButton("取消", cancelSheet, Modifier.weight(1f).testTag("node_config_cancel"), enabled = !busy, minHeight = 48.dp)
                    com.hewei.hukori.ui.design.HukoriDialogButton("确定", saveSheet, Modifier.weight(1f).testTag("node_config_save"), enabled = !busy, primary = true, minHeight = 48.dp)
                }
            }
        }) {
            if (testRecord != null) {
                val label = when (testRecord.status) {
                    RunStatus.SUCCESS -> if (edit.kind == CapabilityKind.CONDITION) "条件通过（真）" else "试运行成功"
                    RunStatus.NOT_MATCHED -> "条件未满足（假）"
                    RunStatus.CANCELLED -> "已停止试运行"
                    RunStatus.TIMED_OUT -> "试运行超时"
                    RunStatus.UNAVAILABLE -> "运行环境不可用"
                    else -> "试运行失败"
                }
                val detail = testRecord.error?.takeIf(String::isNotBlank)
                    ?: testRecord.runtimeDurationNs?.let { "${it / 1_000_000L} ms" }.orEmpty()
                HintText(if (detail.isNotBlank()) "$label：$detail" else label, error = testRecord.status != RunStatus.SUCCESS)
            }
            NodeConfigurationContent(vm, edit, acceptsInput = { editorActions.acceptsInput })
            com.hewei.hukori.ui.design.HukoriReveal(saveError.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage){HintText(saveError,true)}
        }
        }
    }
}
}

internal fun nodeTypeTitle(fragment: NodeFragment, vm: HukoriViewModel): String = fragment.component?.let(vm.repo::cachedCapability)?.name
    ?: fragment.trigger?.spec?.title() ?: fragment.title
internal fun nodeTitle(fragment:NodeFragment,vm:HukoriViewModel):String =
    (fragment.node?.editor?.name ?: fragment.trigger?.editor?.name).orEmpty().ifBlank{nodeTypeTitle(fragment,vm)}

@Composable internal fun NodeConfigurationPage(vm: HukoriViewModel, edit: NodeEditSession, back: () -> Unit, saved: () -> Unit, open: (Route) -> Unit, branchId:String = "") {
    val observed by edit.child.working.collectAsState()
    val fragment = observed.fragment(edit.kind, edit.id) ?: return
    val ask by edit.confirmExit.collectAsState()
    val recovery by edit.child.recovery.collectAsState()
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf("") }
    var hookValidationError by remember(edit.key) { mutableStateOf("") }
    val editorActions = rememberNodeEditorActions(edit, onFinished = { if (it) saved() else back() }, onError = { error = it })
    val busy = editorActions.busy
    fun leave() = editorActions.leave()
    fun save() {
        if (hookValidationError.isNotEmpty()) {
            error = hookValidationError
            return
        }
        editorActions.finish(true)
    }
    LiveEditBackHandler(edit.child.working, { edit.modified }, busy = busy, onBack = ::leave)
    val running by vm.executions.running.collectAsState()
    val records by vm.executions.records.collectAsState()
    var lastTestAt by remember(edit.key) { mutableLongStateOf(0L) }
    var lastTestActionsOnly by remember(edit.key) { mutableStateOf(edit.kind == CapabilityKind.ACTION) }
    var dismissedTestId by remember(edit.key) { mutableStateOf("") }
    val testRuleId = observed.id
    val isTesting = running[testRuleId] != null
    val testRecord = remember(records, testRuleId, lastTestAt, dismissedTestId) {
        if (lastTestAt <= 0L) null
        else records.firstOrNull {
            it.ruleId == testRuleId && it.startedAt >= lastTestAt - 2000L && it.status != RunStatus.RUNNING && it.id != dismissedTestId
        }
    }
    fun startNodeTestRun(snap: RuleDefinition, actionsOnly: Boolean) {
        dismissedTestId = ""
        lastTestAt = System.currentTimeMillis()
        lastTestActionsOnly = actionsOnly
        vm.executions.run(snap.copy(name = snap.name.ifBlank { "未命名测试指令" }), actionsOnly = actionsOnly)
    }
    val testAction: @Composable RowScope.() -> Unit = {
        val testableNode = fragment.node
        if (testableNode != null && edit.kind in setOf(CapabilityKind.CONDITION, CapabilityKind.ACTION)) {
            com.hewei.hukori.ui.design.TopBarIconButton(
                onClick = {
                    if (!editorActions.acceptsInput) return@TopBarIconButton
                    if (isTesting) {
                        vm.executions.cancelRule(testRuleId)
                    } else {
                        val snap = observed.copy(name = observed.name.ifBlank { "未命名测试指令" })
                            .singleNodeSnapshot(edit.kind, testableNode)
                        startNodeTestRun(snap, edit.kind == CapabilityKind.ACTION)
                    }
                },
                icon = if (isTesting) controlIcon("material:Stop") else com.hewei.hukori.ui.design.AppSymbols.Play,
                contentDescription = if (isTesting) "停止试运行" else if (edit.kind == CapabilityKind.CONDITION) "测试条件" else "试运行",
                enabled = !busy,
                modifier = Modifier.testTag("node_config_test_run"),
            )
        }
    }
    val testBanner: @Composable () -> Unit = {
        if (testRecord != null) {
            val label = when (testRecord.status) {
                RunStatus.SUCCESS -> if (!lastTestActionsOnly) "条件通过（真）" else "试运行成功"
                RunStatus.NOT_MATCHED -> "条件未满足（假）"
                RunStatus.CANCELLED -> "已停止试运行"
                RunStatus.TIMED_OUT -> "试运行超时"
                RunStatus.UNAVAILABLE -> "运行环境不可用"
                else -> "试运行失败"
            }
            val detail = testRecord.error?.takeIf(String::isNotBlank)
                ?: testRecord.runtimeDurationNs?.let { "${it / 1_000_000L} ms" }.orEmpty()
            Card(Modifier.fillMaxWidth().testTag("node_test_result_banner")) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(label, style = top.yukonga.miuix.kmp.theme.MiuixTheme.textStyles.main, color = if (testRecord.status == RunStatus.SUCCESS) top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.primary else top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.error)
                        if (detail.isNotBlank()) Text(detail, style = top.yukonga.miuix.kmp.theme.MiuixTheme.textStyles.footnote1, color = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                    TextButton("查看日志", { open(Route.Logs(testRuleId, actionsOnly = lastTestActionsOnly)) })
                    EditorIcon("Close", "关闭结果") { dismissedTestId = testRecord.id }
                }
            }
        }
    }
    val actions: @Composable RowScope.() -> Unit = {
        testAction()
        com.hewei.hukori.ui.design.TopBarIconButton(onClick = ::save, icon = com.hewei.hukori.ui.design.AppSymbols.Ok, contentDescription = "保存", modifier = Modifier.testTag("node_config_save"), enabled = !busy)
    }
    val overlay: @Composable () -> Unit = {
        FormOverlayDialog(show=error.isNotEmpty(), title = "请检查配置", summary = error, onDismissRequest = { error = "" }) {
            com.hewei.hukori.ui.design.HukoriDialogButton("继续编辑", { error = "" }, Modifier.fillMaxWidth(), primary = true)
        }
        RecoveryDialog(recovery != null, { scope.launch { edit.restoreRecovery() } }, { scope.launch { edit.child.declineRecovery() } }, recovery = recovery)
        DiscardNodeDialog(ask && LocalEntryActive.current, { edit.confirmExit.value = false }, discard = { editorActions.finish(false) })
    }
    CompositionLocalProvider(LocalNodeNavigate provides open) { NodeInputScope(vm,edit) {
    if(hookEditorSpec(fragment) != null) {
        HookEditorPage(vm, edit.key, ::leave, edit.id, actions = actions, overlay = overlay, acceptsInput = { editorActions.acceptsInput }, onValidationError = { hookValidationError = it }, open = open)
    } else if(fragment.node?.let { ExecutionDomains.providerOf(it) in ExecutionDomains.providers } == true) {
        ExecutionDomainWorkspace(vm, edit, requireNotNull(fragment.node), back = ::leave, save = ::save, busy = busy, open = open, overlay = overlay, extraActions = testAction, testBanner = if (testRecord != null) testBanner else null, onTestRun = ::startNodeTestRun)
    } else if(fragment.node?.component == null && fragment.node?.provider in FlowCapabilities.providers) {
        FlowWorkspace(vm, edit, requireNotNull(fragment.node), branchId, "", ::leave, ::save, busy, open, overlay, acceptsInput = { editorActions.acceptsInput }, extraActions = testAction, testBanner = if (testRecord != null) testBanner else null, onTestRun = ::startNodeTestRun)
    } else PageList(nodeTitle(edit.value, vm), ::leave, actions = actions, overlay = overlay) {
        if (testRecord != null) {
            item(key = "node_test_result_banner") { testBanner() }
        }
        val pinnedDefinition = fragment.component?.let { BuiltinCapabilities.find(it.id, it.version) }
        val nativeFieldForm = nativeFieldEditorSpec(fragment, pinnedDefinition) != null
        if(fileMediaEditorSpec(fragment) != null || nativeFieldForm) {
            // Bounded trigger forms keep their fields and match groups in one content tree.
            // First edits materialize references without moving focused match inputs.
            // This also avoids stale alignment-line descendants during lazy group recycling.
            item(key = edit.id, contentType = "native-trigger-form") { NodeConfigurationContent(vm, edit, acceptsInput = { editorActions.acceptsInput }) }
        } else {
            item { NodeConfigurationContent(vm, edit, acceptsInput = { editorActions.acceptsInput }, includeMatches = false) }
            val spec = fragment.trigger?.spec?.takeIf { fragment.component == null }
            if(spec != null) triggerMatchTextFields(spec.provider).forEach { field ->
                sectionTitle(field.label)
                item {
                    TriggerMatchInputs(spec, field) {
                        if (editorActions.acceptsInput) {
                            edit.update(edit.value.copy(trigger = requireNotNull(edit.value.trigger).copy(spec = it)))
                        }
                    }
                }
            }
        }
    }
}
}
}
