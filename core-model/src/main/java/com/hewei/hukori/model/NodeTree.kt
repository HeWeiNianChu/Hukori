package com.hewei.hukori.model

import java.util.UUID

/** Shared traversal for flow containers and dialog callbacks; never closes borrowed nodes. */
object NodeTree {
    const val MAX_UI_PRESENTATION_NESTING_DEPTH = 1

    data class Entry(val node: ScriptNode, val kind: CapabilityKind)
    data class NestingInfo(
        val totalDepth: Int = 0,
        val presentationContainers: Int = 0,
        val breadcrumbs: List<String> = emptyList(),
    )

    fun isPresentationProvider(provider: String): Boolean =
        provider in DialogCapabilities.providers || provider in NotificationSpecs.publishers

    fun isPresentationContainer(node: ScriptNode): Boolean =
        DialogCapabilities.providerOf(node) in DialogCapabilities.providers ||
            NotificationSpecs.providerOf(node) in NotificationSpecs.publishers

    /** Maximum nested dialog/notification container chain contained inside this node (inclusive). */
    fun maxPresentationContainers(node: ScriptNode, depth: Int = 0): Int {
        if (depth > 16) return 16
        val self = if (isPresentationContainer(node)) 1 else 0
        val childMax = children(node).maxOfOrNull { maxPresentationContainers(it.node, depth + 1) } ?: 0
        return self + childMax
    }

    /** Compute real tree depth, inclusive presentation container count, and ancestor trail from the rule root. */
    fun nestingInfo(rule: RuleDefinition, targetId: String): NestingInfo {
        if (targetId.isBlank()) return NestingInfo()
        fun nodeLabel(node: ScriptNode, kind: CapabilityKind): String =
            node.editor.name.ifBlank { NodeFragment(kind, node = node).title }

        fun search(
            nodes: List<Entry>,
            depth: Int,
            containers: Int,
            trail: List<String>,
        ): NestingInfo? {
            if (depth > 16) return null
            for (entry in nodes) {
                val node = entry.node
                val nextContainers = containers + if (isPresentationContainer(node)) 1 else 0
                val nextTrail = trail + nodeLabel(node, entry.kind)
                if (node.id == targetId) {
                    return NestingInfo(
                        totalDepth = depth,
                        presentationContainers = nextContainers,
                        breadcrumbs = nextTrail,
                    )
                }
                val found = when {
                    DialogCapabilities.providerOf(node) in DialogCapabilities.providers -> {
                        val spec = runCatching { DialogCapabilities.parse(node) }.getOrNull()
                        if (spec == null) null else {
                            spec.buttons.firstNotNullOfOrNull { button ->
                                val label = button.label.ifBlank { "按钮" }
                                search(
                                    button.actions.mapNotNull { it.node }.map { Entry(it, CapabilityKind.ACTION) },
                                    depth + 1,
                                    nextContainers,
                                    nextTrail + label,
                                )
                            } ?: spec.items.firstNotNullOfOrNull { item ->
                                val label = item.title.ifBlank { "选项" }
                                search(
                                    item.actions.mapNotNull { it.node }.map { Entry(it, CapabilityKind.ACTION) },
                                    depth + 1,
                                    nextContainers,
                                    nextTrail + label,
                                )
                            }
                        }
                    }
                    NotificationSpecs.providerOf(node) in NotificationSpecs.publishers -> {
                        val spec = runCatching { NotificationSpecs.parse(node) }.getOrNull()
                        if (spec == null) null else {
                            search(
                                spec.bodyActions.mapNotNull { it.node }.map { Entry(it, CapabilityKind.ACTION) },
                                depth + 1,
                                nextContainers,
                                nextTrail + "正文点击",
                            ) ?: spec.buttons.firstNotNullOfOrNull { button ->
                                val label = button.label.ifBlank { "通知按钮" }
                                search(
                                    button.actions.mapNotNull { it.node }.map { Entry(it, CapabilityKind.ACTION) },
                                    depth + 1,
                                    nextContainers,
                                    nextTrail + label,
                                )
                            }
                        }
                    }
                    else -> search(children(node), depth + 1, nextContainers, nextTrail)
                }
                if (found != null) return found
            }
            return null
        }

        val roots = rule.conditions.map { Entry(it, CapabilityKind.CONDITION) } +
            rule.actions.map { Entry(it, CapabilityKind.ACTION) }
        return search(roots, 0, 0, emptyList()) ?: NestingInfo()
    }

    /** Whether adding a presentation container child inside [containerId] stays within the UI cap. */
    fun canAddPresentationChild(
        rule: RuleDefinition,
        containerId: String,
        maxNestedLevels: Int = MAX_UI_PRESENTATION_NESTING_DEPTH,
    ): Boolean {
        if (containerId.isBlank()) return true
        return nestingInfo(rule, containerId).presentationContainers <= maxNestedLevels
    }

    /** Whether inserting [fragment] into [containerId] respects the UI presentation nesting cap. */
    fun canInsertPresentationFragment(
        rule: RuleDefinition,
        containerId: String,
        fragment: NodeFragment,
        maxNestedLevels: Int = MAX_UI_PRESENTATION_NESTING_DEPTH,
    ): Boolean {
        if (containerId.isBlank()) return true
        val node = fragment.node ?: return true
        val addedContainers = maxPresentationContainers(node)
        if (addedContainers == 0) return true
        return nestingInfo(rule, containerId).presentationContainers + addedContainers <= maxNestedLevels + 1
    }

    /** Readable breadcrumb path for a collection owned by [nodeId] at [address]. */
    fun collectionBreadcrumbs(rule: RuleDefinition, nodeId: String, address: String): List<String> {
        val info = nestingInfo(rule, nodeId)
        val owner = find(rule.actions + rule.conditions, nodeId) ?: return info.breadcrumbs
        val parts = address.split('/').filter(String::isNotEmpty)
        val extra = mutableListOf<String>()
        var index = 0
        while (index < parts.size) {
            when (val seg = parts[index]) {
                "items" -> {
                    extra += "选项"
                    val itemId = parts.getOrNull(index + 1)
                    if (itemId != null && DialogCapabilities.providerOf(owner) in DialogCapabilities.providers) {
                        val title = runCatching {
                            DialogCapabilities.editorIds(DialogCapabilities.parse(owner)).items
                                .firstOrNull { it.editorId == itemId }?.title.orEmpty()
                        }.getOrDefault("")
                        if (title.isNotBlank()) extra += title
                        index++
                    }
                }
                "fields" -> {
                    extra += if (HukoriNetworkActions.providerOf(owner) in HukoriNetworkActions.providers) "表单字段" else "表单字段"
                    val fieldId = parts.getOrNull(index + 1)
                    if (fieldId != null && DialogCapabilities.providerOf(owner) in DialogCapabilities.providers) {
                        val title = runCatching {
                            DialogCapabilities.editorIds(DialogCapabilities.parse(owner)).fields
                                .firstOrNull { it.editorId == fieldId }?.let { it.label.ifBlank { it.key } }.orEmpty()
                        }.getOrDefault("")
                        if (title.isNotBlank()) extra += title
                        index++
                    }
                }
                "options" -> extra += "选项"
                "buttons" -> {
                    extra += if (NotificationSpecs.providerOf(owner) in NotificationSpecs.publishers) "通知按钮" else "按钮"
                    val buttonId = parts.getOrNull(index + 1)
                    if (buttonId != null) {
                        val label = when {
                            DialogCapabilities.providerOf(owner) in DialogCapabilities.providers -> runCatching {
                                DialogCapabilities.editorIds(DialogCapabilities.parse(owner)).buttons
                                    .firstOrNull { it.editorId == buttonId }?.label.orEmpty()
                            }.getOrDefault("")
                            NotificationSpecs.providerOf(owner) in NotificationSpecs.publishers -> runCatching {
                                NotificationSpecs.editorIds(NotificationSpecs.parse(owner)).buttons
                                    .firstOrNull { it.id == buttonId }?.label.orEmpty()
                            }.getOrDefault("")
                            else -> ""
                        }
                        if (label.isNotBlank()) extra += label
                        index++
                    }
                }
                "actions" -> extra += "后续动作"
                "bodyActions" -> extra += "正文点击动作"
                "messages" -> extra += "消息记录"
                "wakeEvents" -> extra += "补充事件"
                "quitEvents" -> extra += "退出事件"
                "condition" -> extra += "等待条件"
                "quitCondition" -> extra += "退出条件"
                "children" -> if (extra.lastOrNull() != "条件") extra += "子条件"
                "requests" -> {
                    extra += "请求"
                    val reqId = parts.getOrNull(index + 1)
                    if (reqId != null && HukoriNetworkActions.providerOf(owner) == HukoriNetworkActions.HTTP) {
                        val label = runCatching {
                            HukoriNetworkActions.http(owner).requests.firstOrNull { it.id == reqId }
                                ?.let { it.editor.name.ifBlank { it.url.ifBlank { it.method } } }.orEmpty()
                        }.getOrDefault("")
                        if (label.isNotBlank()) extra += label
                        index++
                    }
                }
                "query" -> extra += "查询参数"
                "headers" -> extra += "请求头"
                "parts" -> extra += "表单文件"
                "outputs" -> extra += "输出变量"
                "extras" -> extra += "Extras"
                else -> Unit
            }
            index++
        }
        return info.breadcrumbs + extra
    }
    private fun unresolvedFlow(node:ScriptNode)=node.component!=null && "spec" !in node.configuration && "spec" !in node.boundParameters && "spec" !in node.component.arguments
    fun children(node: ScriptNode): List<Entry> = when {
        unresolvedFlow(node) -> emptyList()
        ExecutionDomains.providerOf(node) in ExecutionDomains.providers -> ExecutionDomains.parse(node).let { s ->
            if(ExecutionDomains.kind(node)==CapabilityKind.ACTION)s.actions.map { Entry(it,CapabilityKind.ACTION) }
            else FlowCapabilities.conditions(s.condition).map { Entry(it,CapabilityKind.CONDITION) }
        }
        ControlCapabilities.providerOf(node) == ControlCapabilities.WAIT -> ControlCapabilities.parseWait(node).let { s ->
            (FlowCapabilities.conditions(s.condition) + FlowCapabilities.conditions(s.quitCondition)).map { Entry(it, CapabilityKind.CONDITION) }
        }
        FlowCapabilities.providerOf(node) in FlowCapabilities.providers -> FlowCapabilities.parse(node).let { s ->
            s.branches.flatMap { b -> FlowCapabilities.conditions(b.condition).map { Entry(it,CapabilityKind.CONDITION) } + b.block.actions.map { Entry(it,CapabilityKind.ACTION) } } +
                s.fallback?.actions.orEmpty().map { Entry(it,CapabilityKind.ACTION) }
        }
        DialogCapabilities.providerOf(node) in DialogCapabilities.providers -> DialogCapabilities.actions(DialogCapabilities.parse(node)).mapNotNull { it.node }.map { Entry(it,CapabilityKind.ACTION) }
        NotificationSpecs.providerOf(node) in NotificationSpecs.publishers -> NotificationSpecs.actions(NotificationSpecs.parse(node)).mapNotNull { it.node }.map { Entry(it,CapabilityKind.ACTION) }
        else -> emptyList()
    }
    fun walk(nodes: List<ScriptNode>, depth: Int = 0): List<ScriptNode> = buildList {
        var total = 0
        fun count(depth: Int) {
            require(depth <= 16 && ++total <= 512) { "执行树（含条件组）超过 16 层或 512 个节点" }
        }
        fun group(value: FlowCondition, depth: Int, visit: (ScriptNode, Int) -> Unit) {
            if (value.node != null) {
                validateKind(value.node, CapabilityKind.CONDITION)
                visit(value.node, depth)
            } else {
                count(depth)
                value.children.forEach { group(it, depth + 1, visit) }
            }
        }
        fun visit(node:ScriptNode,d:Int) {
            count(d);add(node)
            val domain=if(ExecutionDomains.providerOf(node) in ExecutionDomains.providers && !unresolvedFlow(node))
                ExecutionDomains.parse(node).also { ExecutionDomains.validate(node,it) } else null
            val flow=if(FlowCapabilities.providerOf(node) in FlowCapabilities.providers && !unresolvedFlow(node))
                FlowCapabilities.parse(node).also { FlowCapabilities.validate(node,it) } else null
            if (ControlCapabilities.providerOf(node) in ControlCapabilities.providers) ControlCapabilities.validate(node)
            val wait=if(ControlCapabilities.providerOf(node)==ControlCapabilities.WAIT && !unresolvedFlow(node)) ControlCapabilities.parseWait(node) else null
            if(DialogCapabilities.providerOf(node) in DialogCapabilities.providers) {
                val spec=DialogCapabilities.parse(node);DialogCapabilities.validate(spec,node.outputKey)
                DialogCapabilities.actions(spec).forEach { a ->
                    require((a.node!=null) xor a.commandId.isNotBlank()) { "后续步骤需要一个动作或指令" }
                    require(a.returns.size<=64 && a.arguments.size<=64);a.returns.values.forEach(ContextOutputNames::checkName)
                }
            }
            if(NotificationSpecs.providerOf(node) in NotificationSpecs.publishers) {
                val spec=NotificationSpecs.parse(node);NotificationSpecs.validate(spec)
                NotificationSpecs.actions(spec).forEach { a->
                    require((a.node!=null) xor a.commandId.isNotBlank()) { "通知后续步骤需要一个动作或指令" }
                    require(a.arguments.size<=64 && a.returns.isEmpty()) { "通知独立执行不写回已结束的父上下文" }
                }
            }
            when {
                domain!=null -> {
                    val spec = domain
                    if (ExecutionDomains.kind(node) == CapabilityKind.CONDITION) group(spec.condition, d + 1, ::visit)
                    else spec.actions.forEach { validateKind(it, CapabilityKind.ACTION); visit(it, d + 1) }
                }
                wait!=null -> {
                    group(wait.condition, d + 1, ::visit)
                    group(wait.quitCondition, d + 1, ::visit)
                }
                flow!=null -> {
                    val spec = flow
                    spec.branches.forEach { branch ->
                        group(branch.condition, d + 1, ::visit)
                        branch.block.actions.forEach { validateKind(it, CapabilityKind.ACTION); visit(it, d + 1) }
                    }
                    spec.fallback?.actions?.forEach { validateKind(it, CapabilityKind.ACTION); visit(it, d + 1) }
                }
                else -> children(node).forEach { e -> validateKind(e.node,e.kind);visit(e.node,d+1) }
            }
        }
        nodes.forEach { visit(it,depth) }
    }
    /** Resource roots and editor lookup must also accept incomplete configuration drafts. */
    fun draftWalk(nodes: List<ScriptNode>): List<ScriptNode> = buildList {
        fun visit(node: ScriptNode, depth: Int) {
            require(depth <= 16 && size < 512) { "动作树超过 16 层或 512 个节点" }
            add(node)
            children(node).forEach { visit(it.node, depth + 1) }
        }
        nodes.forEach { visit(it, 0) }
    }
    fun executable(nodes:List<ScriptNode>):List<ScriptNode> = buildList {
        fun visit(n:ScriptNode,depth:Int) {
            if(!n.enabled)return
            require(depth<=16 && size<512);add(n)
            if (ControlCapabilities.providerOf(n) == ControlCapabilities.WAIT) {
                val s = ControlCapabilities.parseWait(n)
                FlowCapabilities.conditions(s.condition).forEach { visit(it, depth + 1) }
                if (s.quitEnabled) FlowCapabilities.conditions(s.quitCondition).forEach { visit(it, depth + 1) }
            } else if(FlowCapabilities.providerOf(n) in FlowCapabilities.providers) {
                val s=FlowCapabilities.parse(n)
                s.branches.filter{it.enabled}.forEach { b ->
                    if(FlowCapabilities.providerOf(n)==FlowCapabilities.IF || s.mode==FlowMode.CONDITIONS)FlowCapabilities.conditions(b.condition).forEach{visit(it,depth+1)}
                    b.block.actions.forEach{visit(it,depth+1)}
                }
                s.fallback?.actions?.forEach{visit(it,depth+1)}
            }else children(n).forEach{visit(it.node,depth+1)}
        }
        nodes.forEach{visit(it,0)}
    }
    fun validateKind(node:ScriptNode,kind:CapabilityKind) {
        val domain = ExecutionDomains.providerOf(node)
        require(domain !in ExecutionDomains.providers || ExecutionDomains.kind(node) == kind) { "执行域类型与集合不一致" }
        // These registries are already sets. Query them directly instead of rebuilding
        // their union for every node on each validation traversal.
        val provider=node.provider
        if(kind==CapabilityKind.CONDITION) require(provider !in ControlCapabilities.actions && provider!=WallpaperAction.PROVIDER &&
            provider !in HukoriNetworkActions.providers && provider !in InputActions.providers && provider !in ScreenToolActions.providers && provider != KeyChordAction.PROVIDER &&
            provider !in GestureCapabilities.actions && provider !in ShortcutCapabilities.providers && provider!=SqlCapability.PROVIDER &&
            provider!=ScreenshotAction.PROVIDER && provider !in SystemControls.actions &&
            provider !in ConnectivityCapabilities.actions && provider !in DeviceCapabilities.actions &&
            provider !in VariableCapabilities.actions && provider !in ApplicationSetCapabilities.actions && provider !in DialogCapabilities.providers &&
            provider !in FlowCapabilities.providers && provider!=ExecutionDomains.ACTION &&
            provider!=ToastCapability.SHOW && provider!=ScreenContent.READ) { "动作不能放入条件列表" }
        else require(provider !in ControlCapabilities.conditions && provider!=GestureCapabilities.RECORDING && provider!=TriggerTags.CONDITION &&
            provider !in SystemControls.conditions && provider !in ConnectivityCapabilities.conditions &&
            provider !in DeviceCapabilities.conditions && provider !in VariableCapabilities.conditions && provider !in ApplicationSetCapabilities.conditions &&
            provider!=ExecutionDomains.CONDITION && provider!=ScreenContent.MATCH) { "条件不能放入动作列表" }
    }
    fun mapChildren(node:ScriptNode,transform:(ScriptNode,CapabilityKind)->ScriptNode):ScriptNode {
        if(unresolvedFlow(node))return node
        if(ExecutionDomains.providerOf(node) in ExecutionDomains.providers) {
            val s=ExecutionDomains.parse(node)
            return ExecutionDomains.withSpec(node,s.copy(actions=s.actions.map { transform(it,CapabilityKind.ACTION) },
                condition=FlowCapabilities.mapConditions(s.condition) { transform(it,CapabilityKind.CONDITION) }))
        }
        if (ControlCapabilities.providerOf(node) == ControlCapabilities.WAIT) {
            if (!ControlCapabilities.hasWaitSpec(node)) return node
            val s = ControlCapabilities.parseWait(node)
            return ControlCapabilities.withWait(node, s.copy(
                condition = FlowCapabilities.mapConditions(s.condition) { transform(it, CapabilityKind.CONDITION) },
                quitCondition = FlowCapabilities.mapConditions(s.quitCondition) { transform(it, CapabilityKind.CONDITION) }))
        }
        if(FlowCapabilities.providerOf(node) in FlowCapabilities.providers) {
            val s=FlowCapabilities.parse(node)
            fun block(b:FlowBlock)=b.copy(actions=b.actions.map { transform(it,CapabilityKind.ACTION) })
            return FlowCapabilities.withSpec(node,s.copy(branches=s.branches.map { it.copy(condition=FlowCapabilities.mapConditions(it.condition) { n->transform(n,CapabilityKind.CONDITION) },block=block(it.block)) },fallback=s.fallback?.let(::block)))
        }
        if(NotificationSpecs.providerOf(node) in NotificationSpecs.publishers) {
            val spec=NotificationSpecs.parse(node)
            fun step(a:DialogActionStep)=a.copy(node=a.node?.let { transform(it,CapabilityKind.ACTION) })
            val mapped=spec.copy(bodyActions=spec.bodyActions.map(::step),buttons=spec.buttons.map { it.copy(actions=it.actions.map(::step)) })
            // Traversal must not migrate a legacy publication or raise its runtime requirement.
            return if(mapped==spec)node else NotificationSpecs.withSpec(node,mapped)
        }
        return DialogCapabilities.mapChildren(node) { transform(it,CapabilityKind.ACTION) }
    }
    fun map(node:ScriptNode,depth:Int=0,transform:(ScriptNode)->ScriptNode):ScriptNode {
        require(depth<=16) { "动作嵌套超过 16 层" }
        return transform(mapChildren(node) { n,_->map(n,depth+1,transform) })
    }
    fun find(nodes:List<ScriptNode>,id:String,depth:Int=0):ScriptNode? {
        if(nodes.isEmpty())return null
        require(depth<=16) { "动作嵌套超过 16 层" }
        return nodes.firstNotNullOfOrNull { if(it.id==id)it else find(children(it).map(Entry::node),id,depth+1) }
    }
    /** Editors may contain unfinished siblings. Lookup checks structure/budget, not save validity. */
    fun findEvent(nodes: List<ScriptNode>, id: String): TriggerInstance? {
        var visited = 0
        fun search(values: List<ScriptNode>, depth: Int): TriggerInstance? {
            if (values.isEmpty()) return null
            require(depth <= 16) { "动作嵌套超过 16 层" }
            for (node in values) {
                require(++visited <= 512) { "动作树超过 512 个节点" }
                ControlCapabilities.allEvents(node).firstOrNull { it.id == id }?.let { return it }
                search(children(node).map(Entry::node), depth + 1)?.let { return it }
            }
            return null
        }
        return search(nodes, 0)
    }
    /** Only lexical predecessors from the same path; never advertise future or sibling-branch outputs. */
    fun preceding(rule:RuleDefinition,id:String):List<Entry> {
        // A completed domain publishes its child outputs to the enclosing path. A
        // conditional branch still owns its path and does not export sibling choices.
        fun published(entry:Entry,depth:Int):List<Entry> {
            require(depth<=16)
            if(!entry.node.enabled)return emptyList()
            val nested=if(ExecutionDomains.providerOf(entry.node) in ExecutionDomains.providers)
                children(entry.node).flatMap { published(it,depth+1) } else emptyList()
            return nested+entry
        }
        fun search(values:List<Entry>,before:List<Entry>,depth:Int,strategy:FlowExecution?,parallel:Boolean=false):List<Entry>? {
            if(values.isEmpty())return null
            require(depth<=16)
            var previous=before
            for(entry in values) {
                val node=entry.node
                if(node.id==id)return previous
                val scope=ExecutionDomains.providerOf(node)
                if(scope in ExecutionDomains.providers) {
                    val spec=ExecutionDomains.parse(node)
                    search(children(node),previous,depth+1,spec.execution,spec.execution==FlowExecution.PARALLEL)?.let{return it}
                } else if (ControlCapabilities.providerOf(node) == ControlCapabilities.WAIT) {
                    val s = ControlCapabilities.parseWait(node)
                    search(FlowCapabilities.conditions(s.condition).map { Entry(it, CapabilityKind.CONDITION) }, previous, depth + 1, strategy, strategy==FlowExecution.PARALLEL)?.let { return it }
                    search(FlowCapabilities.conditions(s.quitCondition).map { Entry(it, CapabilityKind.CONDITION) }, previous, depth + 1, strategy, strategy==FlowExecution.PARALLEL)?.let { return it }
                } else if(FlowCapabilities.providerOf(node) in FlowCapabilities.providers) {
                    val spec=FlowCapabilities.parse(node)
                    for(branch in spec.branches) {
                        val conditionNodes=if(FlowCapabilities.providerOf(node)==FlowCapabilities.IF || spec.mode==FlowMode.CONDITIONS)
                            FlowCapabilities.conditions(branch.condition).map {Entry(it,CapabilityKind.CONDITION)} else emptyList()
                        search(conditionNodes,previous,depth+1,strategy,strategy==FlowExecution.PARALLEL)?.let{return it}
                        val inputs=previous+conditionNodes.filter{it.node.enabled}
                        search(branch.block.actions.map{Entry(it,CapabilityKind.ACTION)},inputs,depth+1,strategy,
                            (strategy ?: branch.block.execution)==FlowExecution.PARALLEL)?.let{return it}
                    }
                    spec.fallback?.let { block->search(block.actions.map{Entry(it,CapabilityKind.ACTION)},previous,depth+1,strategy,
                        (strategy ?: block.execution)==FlowExecution.PARALLEL)?.let{return it} }
                } else search(children(node),previous+entry,depth+1,strategy,strategy==FlowExecution.PARALLEL)?.let{return it}
                if(node.enabled && !parallel)previous=previous+published(entry,depth)
            }
            return null
        }
        return search(rule.conditions.map{Entry(it,CapabilityKind.CONDITION)}+rule.actions.map{Entry(it,CapabilityKind.ACTION)},emptyList(),0,null).orEmpty()
    }
    /** Pinned component bodies keep stable descendant identities within each instance. */
    fun scopeChildren(node:ScriptNode):ScriptNode {
        var position=0
        val scoped = mapChildren(node) { child,_ ->
            map(child) { descendant -> descendant.copy(id=UUID.nameUUIDFromBytes("${node.id}/template/${position++}".toByteArray(Charsets.UTF_8)).toString()) }
        }
        return ControlCapabilities.mapEvents(scoped) { event -> event.copy(id = UUID.nameUUIDFromBytes("${node.id}/event/${event.id}".toByteArray(Charsets.UTF_8)).toString()) }
    }
    fun newInstance(node:ScriptNode):ScriptNode = map(node) { n ->
        val renamed=n.copy(id=UUID.randomUUID().toString())
        if(KeyChordAction.providerOf(renamed) == KeyChordAction.PROVIDER) {
            KeyChordAction.withSpec(renamed, KeyChordAction.parse(renamed).let { spec -> spec.copy(members = spec.members.map { it.copy(id = UUID.randomUUID().toString()) }) })
        } else if(ExecutionDomains.providerOf(renamed) in ExecutionDomains.providers && !unresolvedFlow(renamed)) {
            val changed=HashMap<String,String>()
            fun group(g:FlowCondition):FlowCondition {
                val id=UUID.randomUUID().toString();changed[g.id]=id
                return g.copy(id=id,children=g.children.map(::group))
            }
            val spec=ExecutionDomains.parse(renamed)
            val next=spec.copy(condition=group(spec.condition))
            ExecutionDomains.withSpec(renamed.copy(editor=renamed.editor.copy(collections=renamed.editor.collections.mapKeys { (path,_)->path.split('/').joinToString("/"){ changed[it] ?: it } })),next)
        }
        else if(ApplicationServices.provider(renamed) in ApplicationServices.intentActions) {
            val spec = ApplicationServices.extras(renamed)
            val ids = spec.extras.associate { it.id to UUID.randomUUID().toString() }
            val names = renamed.editor.collections.mapKeys { (path, _) -> path.split('/').joinToString("/") { ids[it] ?: it } }
            ApplicationServices.withExtras(renamed.copy(editor=renamed.editor.copy(collections=names)), spec.copy(extras=spec.extras.map { it.copy(id=ids.getValue(it.id)) }))
        } else if (ControlCapabilities.providerOf(renamed) == ControlCapabilities.WAIT && !unresolvedFlow(renamed)) ControlCapabilities.freshWait(renamed)
        else if(FlowCapabilities.providerOf(renamed) !in FlowCapabilities.providers || unresolvedFlow(renamed))renamed else {
            val s=FlowCapabilities.parse(renamed)
            val changed=mutableMapOf<String,String>()
            fun fresh(id:String)=UUID.randomUUID().toString().also{changed[id]=it}
            fun ids(g:FlowCondition):FlowCondition=g.copy(id=fresh(g.id),children=g.children.map(::ids))
            val branches=s.branches.map { it.copy(id=fresh(it.id),condition=ids(it.condition)) }
            val names=renamed.editor.collections.mapKeys{(path,_)->path.split('/').joinToString("/"){changed[it] ?: it}}
            FlowCapabilities.withSpec(renamed.copy(editor=renamed.editor.copy(collections=names)),s.copy(branches=branches))
        }
    }
    /** A flow list address is a branch ID plus either actions, or a condition-group ID. */
    fun editList(node:ScriptNode,branchId:String,groupId:String,change:(List<ScriptNode>)->List<ScriptNode>):ScriptNode {
        val s=FlowCapabilities.parse(node)
        if(branchId=="default")return FlowCapabilities.withSpec(node,s.copy(fallback=requireNotNull(s.fallback).let { it.copy(actions=change(it.actions)) }))
        var found=false
        fun group(g:FlowCondition):FlowCondition = if(g.id==groupId) {
            found=true;g.copy(children=change(g.children.mapNotNull { it.node }).also { require(g.children.all { it.node!=null }) { "混合条件组请按节点编辑" } }.map { n->g.children.find { it.node?.id==n.id } ?: FlowCondition(node=n) })
        } else g.copy(children=g.children.map(::group))
        val branches=s.branches.map { b -> if(b.id!=branchId)b else if(groupId.isBlank()) {found=true;b.copy(block=b.block.copy(actions=change(b.block.actions)))} else b.copy(condition=group(b.condition)) }
        check(found) { "分支或条件组已移除" }
        return FlowCapabilities.withSpec(node,s.copy(branches=branches))
    }
    fun insert(node:ScriptNode,branchId:String,groupId:String,value:ScriptNode):ScriptNode {
        if(groupId.isBlank())return editList(node,branchId,groupId) { require(it.size<64);it+value }
        val s=FlowCapabilities.parse(node);var found=false
        fun group(g:FlowCondition):FlowCondition=if(g.id==groupId){found=true;require(g.node==null && g.children.size<64);g.copy(children=g.children+FlowCondition(node=value))}else g.copy(children=g.children.map(::group))
        val next=s.copy(branches=s.branches.map{if(it.id==branchId)it.copy(condition=group(it.condition))else it})
        check(found){"条件组已移除"};return FlowCapabilities.withSpec(node,next)
    }
}
