package com.hewei.hukori.data

import com.hewei.hukori.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable data class NodeEditEnvelope(val request: NodeEditRequest, val initial: RuleDefinition, val parentWorking: RuleDefinition)

@Serializable data class NodeEditRequest(
    val parentKey: String, val original: NodeFragment, val insertion: InsertionTarget? = null,
    val recentCapability: String = "", val branchId:String = "", val collectionAddress:String = "",
)
fun RuleDefinition.fragment(kind: CapabilityKind, id: String): NodeFragment? = when(kind) {
    CapabilityKind.TRIGGER -> (triggerInstances().find { it.id == id }
        ?: NodeTree.findEvent(conditions+actions,id))?.let { NodeFragment(kind, trigger = it) }
    CapabilityKind.CONDITION -> NodeTree.find(conditions+actions,id)?.let { NodeFragment(kind, node = it) }
    CapabilityKind.ACTION -> NodeTree.find(actions+conditions,id)?.let { NodeFragment(kind, node = it) }
}
val NodeFragment.instanceId: String get() = trigger?.id ?: requireNotNull(node).id

/** Resolve only native editors with no component parameter contract to preserve. */
fun builtinNativeEditorFragment(fragment: NodeFragment): NodeFragment? {
    val node = fragment.node ?: return null
    val reference = node.component ?: return null
    val definition = BuiltinCapabilities.find(reference.id, reference.version) ?: return null
    if (definition.kind != fragment.kind || !definition.builtin ||
        definition.parameters.isNotEmpty() || reference.arguments.isNotEmpty()) return null
    val body = definition.script ?: return null
    val flow = fragment.kind == CapabilityKind.ACTION && body.provider in FlowCapabilities.providers &&
        reference.id == "builtin.action.${body.provider}"
    val script = body.provider.isEmpty() && reference.id ==
        "builtin.${fragment.kind.name.lowercase()}.${body.language.name.lowercase()}"
    if (!flow && !script) return null
    // Reuse the pinned execution payload while preserving instance identity, hidden
    // execution options, output names, notes and editor metadata. Descendant IDs
    // use the same per-instance scoping as component resolution.
    val native = CapabilityRules.editorBody(node, definition).copy(component = null)
    return fragment.copy(node = NodeTree.scopeChildren(native))
}

private fun restoreUnchangedBuiltinTrigger(original: NodeFragment, candidate: NodeFragment): NodeFragment {
    val origTrigger = original.trigger ?: return candidate
    val ref = origTrigger.component ?: return candidate
    val candTrigger = candidate.trigger ?: return candidate
    if (candTrigger.component != null || ref.arguments.isNotEmpty()) return candidate
    val templateSpec = BuiltinCapabilities.find(ref.id, ref.version)
        ?.takeIf { it.builtin && it.parameters.isEmpty() }?.trigger ?: return candidate
    return if (candTrigger.spec.copy(hook = candTrigger.spec.hook?.canonical()) ==
        templateSpec.copy(hook = templateSpec.hook?.canonical())
    ) {
        candidate.copy(
            trigger = origTrigger.copy(
                enabled = candTrigger.enabled,
                note = candTrigger.note,
                tag = candTrigger.tag,
                contextKeyOverrides = candTrigger.contextKeyOverrides,
                editor = candTrigger.editor,
            ),
        )
    } else candidate
}

/** The child command is private to this editor; only confirm may change its parent. */
class NodeEditSession internal constructor(
    val request: NodeEditRequest, val child: CommandEditSession,
    private val parent: CommandEditSession, private val repo: Repository,
    private val parentWorking: RuleDefinition,
    private val retire: () -> Unit,
) {
    val commandPersisted get() = parent.persisted
    val key get() = child.key
    val kind get() = request.original.kind
    val id get() = request.original.instanceId
    val original get() = request.original
    val editorValue get() = requireNotNull(child.working.value.fragment(kind, id)) { "节点已被移除" }
    private val nativeEditorBaseline = child.baseline.fragment(kind, id)?.takeIf {
        it.node?.component == null && it != original && builtinNativeEditorFragment(original) != null
    }
    // A private editor view is not a user edit. Unchanged confirm/cancel and dirty
    // state retain the exact reference, including any dormant instance payload.
    val value: NodeFragment
        get() = editorValue.let { current ->
            if (nativeEditorBaseline != null && current.canonical() == nativeEditorBaseline.canonical()) {
                original
            } else {
                restoreUnchangedBuiltinTrigger(original, current)
            }
        }
    val modified get() = value.canonical() != original.canonical()
    val confirmExit = MutableStateFlow(false)
    val windowReference = MutableStateFlow<RuntimeWindowState?>(null)
    private val captureDelegate=lazy { EditorCapabilityCapture(transport={
        EditorCapabilityCapture.binder(repo.runtime.value ?: error("系统运行时未连接"))
    },runtimeEvents=repo.runtime) }
    val capabilityCapture get()=captureDelegate.value
    private val shortcutListDelegate=lazy { EditorShortcutList(repo.runtime) }
    val shortcutList get()=shortcutListDelegate.value
    fun shortcutTarget():ShortcutTarget {
        val node=requireNotNull(value.node)
        return ShortcutCapabilities.parse(node.component?.arguments ?: (node.configuration+node.boundParameters))
    }
    fun setShortcutTarget(target:ShortcutTarget) {
        ShortcutCapabilities.validate(target,complete=false)
        val current=value;val node=requireNotNull(current.node);val fields=ShortcutCapabilities.configuration(target)
        update(current.copy(node=if(node.component==null)node.copy(configuration=node.configuration+fields,boundParameters=node.boundParameters-"shortcut")
            else node.copy(component=requireNotNull(node.component).copy(arguments=requireNotNull(node.component).arguments+fields))))
    }
    fun captureNfc() {
        val original=value.trigger ?: error("不是 NFC 触发器")
        capabilityCapture.start(CapabilityCaptureRequest("NFC")) { result ->
            check(!closed && !child.closed) { "采集草稿已结束" }
            val current=value;val trigger=requireNotNull(current.trigger)
            check(trigger.id==original.id && trigger.component==original.component && trigger.spec==original.spec) { "读卡期间配置已改变，请重新读取" }
            val uid=kotlinx.serialization.json.JsonPrimitive(NfcTriggers.normalize(result.uid).also{require(it.isNotEmpty())})
            update(current.copy(trigger=if(trigger.component==null)trigger.copy(spec=trigger.spec.copy(configuration=trigger.spec.configuration+("uid" to uid)))
                else trigger.copy(component=null,spec=TriggerSpec(NfcTriggers.ID,configuration=mapOf("uid" to uid)))))
        }
    }
    fun captureShortcut() {
        val selected=shortcutTarget()
        require(selected.packageName.isNotEmpty()) { "请选择采集应用" }
        capabilityCapture.start(CapabilityCaptureRequest("PIN",selected.packageName,selected.userId,selected.profile)) { result ->
            check(!closed && !child.closed) { "采集草稿已结束" }
            val current=shortcutTarget()
            check(current.packageName==selected.packageName && current.userId==selected.userId && current.profile==selected.profile) { "采集应用已改变" }
            val target=requireNotNull(result.shortcut)
            require(target.packageName==selected.packageName && target.profile==selected.profile && (selected.userId==-1 || selected.userId==target.userId)) { "采集结果不属于选择的应用或用户" }
            ShortcutCapabilities.validate(target)
            setShortcutTarget(target.copy(profile=selected.profile))
        }
    }
    private val commitLock = Mutex()
    private var applied = false
    var closed = false; private set
    fun update(value: NodeFragment) {
        check(!closed)
        child.update(child.working.value.updateNode(kind, id) { value })
    }
    fun validate(fragment: NodeFragment = value) {
        if(request.collectionAddress=="hookExpressions") {
            val hook=requireNotNull(fragment.trigger?.spec?.hook)
            require(hook.expressions.size<=32){"同步表达式最多32项"}
            require(hook.expressions.map{it.editorId}.filter(String::isNotBlank).let{it.distinct().size==it.size}){"表达式标识重复"}
            hook.expressions.forEach{require(it.editor.name.length<=256){"编辑名称最多256字"}}
            return
        }
        if(request.collectionAddress.isNotBlank() && fragment.trigger?.let(KeyTriggers::providerOf) in KeyTriggers.ids) {
            EditorCollections.validateDraft(requireNotNull(fragment.trigger),request.collectionAddress)
            return
        }
        if(request.collectionAddress.isNotBlank()) {
            val node=requireNotNull(fragment.node)
            val definition=node.component?.let(repo::cachedCapability)
            val template=definition?.script
            val body=if(template==null)node else if(template.provider == KeyChordAction.PROVIDER) CapabilityRules.editorBody(node,definition)
                else node.copy(provider=template.provider,configuration=template.configuration+node.configuration,boundParameters=template.boundParameters+node.boundParameters)
            EditorCollections.validateDraft(body,request.collectionAddress)
            return // Parent node confirmation still performs complete capability validation.
        }
        val checked=if(request.branchId.isNotBlank() && fragment.node?.provider in FlowCapabilities.providers) {
            val n=requireNotNull(fragment.node);val spec=FlowCapabilities.parse(n)
            val selected=if(request.branchId=="default")spec.copy(branches=listOf(FlowBranch(enabled=false)),fallback=spec.fallback)
                else spec.copy(branches=listOf(requireNotNull(spec.branches.find{it.id==request.branchId}) { "分支已移除" }),fallback=null)
            fragment.copy(node=FlowCapabilities.withSpec(n,selected))
        } else fragment
        val candidate = RuleDefinition(enabled = false, hook = null, automatic = kind != CapabilityKind.ACTION,
            triggers = checked.trigger?.let(::listOf).orEmpty(),
            conditions = if(kind == CapabilityKind.CONDITION) listOf(requireNotNull(checked.node)) else emptyList(),
            actions = if(kind == CapabilityKind.ACTION) listOf(requireNotNull(checked.node)) else emptyList())
        val resolved = CapabilityRules.resolve(candidate, repo::capability)
        Wire.validateRule(resolved)
        resolved.triggerInstances().forEach { CapabilityRules.validateTrigger(it.spec) }
        NodeTree.walk(resolved.actions + resolved.conditions).forEach { node ->
            if(node.provider in HukoriNetworkActions.providers) HukoriNetworkActions.validate(node)
            if(node.provider in ScreenContent.nodes) ScreenContent.validate(node)
            if(node.provider in SystemControls.providers) SystemControls.parse(node, deferred = true)
            if(node.provider in ConnectivityCapabilities.providers) ConnectivityCapabilities.parse(node, deferred = true)
            if(node.provider in DeviceCapabilities.providers) DeviceCapabilities.parse(node)
            VariableCapabilities.validateConfiguration(node)
            if(node.provider == ToastCapability.SHOW) require(ToastCapability.parse(node).message.isNotBlank()) { "请输入吐司文本" }
        }
    }
    suspend fun restoreRecovery() {
        if(parent.recovery.value != null) parent.restoreRecovery()
        else if(parent.working.value == parent.baseline) parent.update(parentWorking)
        child.restoreRecovery()
        val restored = editorValue
        val template = nativeEditorBaseline?.node
        if (template != null && restored.node?.component == original.node?.component) {
            // Legacy recovery stores the old reference. Reuse the frozen editor
            // payload while retaining any restored instance options and metadata.
            update(restored.copy(node = requireNotNull(restored.node).copy(
                language = template.language, source = template.source, provider = template.provider,
                configuration = template.configuration, boundParameters = template.boundParameters,
                component = null)))
            child.flush()
        }
    }
    suspend fun confirm() = commitLock.withLock {
        check(!closed && !parent.closed) { "编辑会话已结束" }
        check(child.recovery.value == null && parent.recovery.value == null) { "请先处理上次未保存的恢复副本" }
        if(!applied) {
        val confirmed = value
        validate(confirmed)
        parent.transform { current ->
            if(request.insertion != null) current.insertNode(request.insertion, confirmed) else {
                check(current.fragment(kind, id) == original) { "节点已在其他位置修改或移除，本次内容仍保留" }
                current.updateNode(kind, id) { confirmed }
            }
        }
        applied = true
        }
        if(request.recentCapability.isNotBlank()) {
            val kindKey = "recent:${kind.name.lowercase()}"
            repo.setCatalogPreference(kindKey, (listOf(request.recentCapability) + repo.catalogPreference(kindKey)).distinct().take(32))
            repo.setCatalogPreference("recent", (listOf(request.recentCapability) + repo.catalogPreference("recent")).distinct().take(64))
        }
        close()
    }
    suspend fun discard() { if(!closed) close() }
    private suspend fun close() {
        if(captureDelegate.isInitialized())capabilityCapture.close()
        if(shortcutListDelegate.isInitialized())shortcutList.close()
        windowReference.value = null
        child.discard()
        closed = true
        retire()
    }
}
