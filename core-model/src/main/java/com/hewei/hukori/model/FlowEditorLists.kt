package com.hewei.hukori.model

import kotlinx.serialization.json.*

object FlowEditorLists {
    data class Group(val value: FlowCondition, val address: String, val depth: Int)

    fun newEditorScript(definition: CapabilityDefinition): ScriptNode {
        val template = requireNotNull(definition.script)
        return when {
            definition.builtin && template.provider in ExecutionDomains.providers -> ExecutionDomains.withSpec(template, ExecutionDomainSpec())
            definition.builtin && template.provider == FlowCapabilities.APPLICATION_SET -> FlowCapabilities.withSpec(template,
                FlowSpec(mode=FlowMode.APPLICATION_SET, branches=listOf(FlowBranch(id="applications",name="每个应用"))))
            definition.builtin && template.provider in FlowCapabilities.providers -> FlowCapabilities.withSpec(template, FlowSpec())
            definition.builtin && template.provider == ControlCapabilities.WAIT -> ControlCapabilities.withWait(template, WaitUntilSpec())
            else -> template
        }
    }

    fun findGroup(branch: FlowBranch, id: String): Group? {
        fun find(current: FlowCondition, address: String, depth: Int): Group? {
            require(depth <= 16) { "条件组合超过 16 层" }
            if (current.id == id) return Group(current, address, depth)
            return current.children.firstNotNullOfOrNull { find(it, "$address/children/${it.id}", depth + 1) }
        }
        return find(branch.condition, "branches/${branch.id}/condition", 0)
    }

    fun children(group: FlowCondition) = if (group.node == null) group.children else listOf(group)

    fun collection(node: ScriptNode, target: InsertionTarget): Pair<ScriptNode, String> {
        if(ExecutionDomains.providerOf(node) in ExecutionDomains.providers) {
            require(node.id==target.containerId && target.kind==ExecutionDomains.kind(node)) { "执行域类型不匹配" }
            if(target.kind==CapabilityKind.ACTION) { require(target.groupId.isBlank() && target.branchId.isBlank());return node to "actions" }
            val spec=ExecutionDomains.parse(node)
            fun find(g:FlowCondition,path:String,depth:Int):String? {
                require(depth<=16)
                if(g.id==target.groupId)return "$path/children"
                return g.children.firstNotNullOfOrNull { find(it,"$path/children/${it.id}",depth+1) }
            }
            val path=requireNotNull(find(spec.condition,"condition",0)) { "执行域条件组已移除" }
            if(path=="condition/children" && spec.condition.node!=null) {
                val root=spec.condition
                return ExecutionDomains.withSpec(node,spec.copy(condition=root.copy(node=null,children=listOf(FlowCondition(node=root.node,editor=root.editor)),editor=EditorMetadata()))) to path
            }
            return node to path
        }
        require(node.id == target.containerId && FlowCapabilities.providerOf(node) in FlowCapabilities.providers)
        val spec = FlowCapabilities.parse(node)
        if (target.branchId == "default") {
            require(target.kind == CapabilityKind.ACTION && target.groupId.isEmpty() && spec.fallback != null) { "默认分支已移除或位置无效" }
            return node to "fallback/actions"
        }
        val branch = requireNotNull(spec.branches.find { it.id == target.branchId }) { "分支已移除" }
        if (target.kind == CapabilityKind.ACTION) {
            require(target.groupId.isEmpty()) { "动作不能放入条件组" }
            return node to "branches/${branch.id}/block/actions"
        }
        require(target.kind == CapabilityKind.CONDITION && (FlowCapabilities.providerOf(node) == FlowCapabilities.IF || spec.mode == FlowMode.CONDITIONS)) { "当前分支不接受条件" }
        val group = requireNotNull(findGroup(branch, target.groupId)) { "条件组已移除" }
        require(group.value.node == null || group.depth == 0) { "条件节点不是条件组" }
        val path = "${group.address}/children"
        if (group.value.node == null) return node to path
        val root = branch.condition
        val promoted = root.copy(node = null, editor = EditorMetadata(), children = listOf(FlowCondition(node = root.node, editor = root.editor)))
        return FlowCapabilities.withSpec(node, spec.copy(branches = spec.branches.map { if (it.id == branch.id) it.copy(condition = promoted) else it })) to path
    }

    fun rowId(entry: EditorCollections.Entry) = (entry.value["node"] as? JsonObject)?.get("id")?.jsonPrimitive?.content ?: entry.id

    fun rename(owner: ScriptNode, target: InsertionTarget, id: String, name: String): ScriptNode {
        require(name.length <= 256) { "名称最多 256 字" }
        if(ExecutionDomains.providerOf(owner) in ExecutionDomains.providers) {
            val (base,address)=collection(owner,target)
            val entry=requireNotNull(EditorCollections.entries(base,address).singleOrNull{rowId(it)==id}) { "节点已移除" }
            return EditorCollections.update(base,address,entry.id,EditorCollections.named(entry,name))
        }
        val spec = FlowCapabilities.parse(owner)
        val branch = spec.branches.find { it.id == target.branchId }
        val root = branch?.condition
        if (target.kind == CapabilityKind.CONDITION && root != null && root.id == target.groupId && root.node?.id == id) {
            require(owner.id == target.containerId && (FlowCapabilities.providerOf(owner) == FlowCapabilities.IF || spec.mode == FlowMode.CONDITIONS))
            val renamed = root.copy(editor = root.editor.copy(name = name))
            return FlowCapabilities.withSpec(owner, spec.copy(branches = spec.branches.map { if (it == branch) it.copy(condition = renamed) else it }))
        }
        val (base, address) = collection(owner, target)
        val entry = requireNotNull(EditorCollections.entries(base, address).singleOrNull { rowId(it) == id }) { "节点已移除" }
        return EditorCollections.update(base, address, entry.id, EditorCollections.named(entry, name))
    }

    fun insert(owner: ScriptNode, target: InsertionTarget, node: ScriptNode): ScriptNode {
        val (base, path) = collection(owner, target)
        NodeTree.validateKind(node, target.kind)
        val rows = EditorCollections.entries(base, path)
        val at = if (target.anchorId.isEmpty()) rows.size else {
            val index = rows.indexOfFirst { rowId(it) == target.anchorId }
            require(index >= 0) { "原节点已移除，请重新选择插入位置" }
            index + if (target.after) 1 else 0
        }
        val entry = if (target.kind == CapabilityKind.CONDITION) Wire.json.encodeToJsonElement(FlowCondition(node = node)) else Wire.json.encodeToJsonElement(node)
        return EditorCollections.set(base, path, rows.map { it.value }.toMutableList().apply { add(at, entry.jsonObject) })
    }

    fun remove(owner: ScriptNode, target: InsertionTarget, id: String): ScriptNode {
        val (base, path) = collection(owner, target)
        val rows = EditorCollections.entries(base, path)
        require(rows.any { rowId(it) == id }) { "节点已移除" }
        return EditorCollections.set(base, path, rows.filterNot { rowId(it) == id }.map { it.value })
    }

    fun reorder(owner: ScriptNode, address: String, ids: List<String>): ScriptNode {
        val rows = EditorCollections.entries(owner, address).associateBy { it.id }
        require(ids.size == rows.size && ids.toSet() == rows.keys) { "列表已改变，请重新排序" }
        return EditorCollections.set(owner, address, ids.map { rows.getValue(it).value })
    }

    fun invalidBranch(node: ScriptNode): String? {
        val spec = FlowCapabilities.parse(node)
        return spec.branches.firstOrNull { branch ->
            runCatching { FlowCapabilities.validate(node, spec.copy(branches = listOf(branch), fallback = null)) }.isFailure
        }?.id
    }
}
