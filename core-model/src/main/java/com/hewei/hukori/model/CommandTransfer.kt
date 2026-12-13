package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.UUID

@Serializable
data class CommandShare(val format: String = "hukori", val version: Int = 7,
    val rules: List<RuleDefinition>, val collections: List<CommandCollection> = emptyList(),
    val components: List<CapabilityDefinition> = emptyList(), val contextMenus: List<ContextMenuEntry> = emptyList(), val images: List<ImageAsset> = emptyList())
data class ImportPreview(val title: String, val rules: List<RuleDefinition>,
    val collections: List<CommandCollection> = emptyList(), val issues: List<String> = emptyList(),
    val components: List<CapabilityDefinition> = emptyList(), val contextMenus: List<ContextMenuEntry> = emptyList(), val images: List<ImageAsset> = emptyList(),
    val gestures: List<GestureResource> = emptyList(), val dynamicGestures: List<String> = emptyList()) {
    val canImport: Boolean get() = issues.isEmpty() && (rules.isNotEmpty() || collections.isNotEmpty() || components.isNotEmpty())
}

/** Explicit conversion: unsupported executable fields always block the entire import. */
object CommandTransfer {
    const val MAX_INPUT_BYTES = 64 * 1024 * 1024
    private val strict = Json { encodeDefaults = true; ignoreUnknownKeys = false }
    fun export(rules: List<RuleDefinition>, groups: List<CommandCollection> = emptyList(), components: List<CapabilityDefinition> = emptyList(), contextMenus: List<ContextMenuEntry> = emptyList(), images: List<ImageAsset> = emptyList()): String {
        val definitions=components.associateBy { it.key }
        require(definitions.size==components.size) { "组件版本重复" }
        components.forEach(CapabilityRules::validate)
        rules.forEach { rule -> CapabilityRules.resolve(rule) { ref -> definitions[ref.key] ?: BuiltinCapabilities.find(ref.id,ref.version) ?: error("分享缺少组件：${ref.key}") } }
        val menus=menuDefinitions(rules,components,contextMenus)
        validateImages(rules, components, images)
        return strict.encodeToString(CommandShare(rules = rules.map{r->InputReferences.normalize(r).copy(commandParameters=r.commandParameters.mapValues{VariableValues.durable(it.value)})}, collections = groups, components = components, contextMenus=menus, images=images)).also {
            require(it.toByteArray().size <= MAX_INPUT_BYTES) { "分享内容超过 64 MiB" }
        }
    }
    fun parse(text: String): ImportPreview {
        require(text.toByteArray().size <= MAX_INPUT_BYTES) { "文件超过 64 MB" }
        val body = text.substringBefore("###------###").trim().removePrefix("\uFEFF")
        DictionaryValues.checkJsonDepth(body,128)
        val obj = strict.parseToJsonElement(body).jsonObject
        if (obj.string("format") == "hukori") {
            val decoded = strict.decodeFromString<CommandShare>(body)
            val share = decoded.copy(rules=decoded.rules.map(InputReferences::normalize))
            require(share.version in 1..7) { "不支持的应弦分享版本" }
            require(share.version == 7 || share.images.isEmpty()) { "旧分享版本不能包含资源表" }
            val rules = share.rules.map { it.commandContent() }
            rules.forEach(Wire::validateRule)
            require(share.components.size<=10000 && share.components.map { it.key }.distinct().size==share.components.size)
            val definitions=share.components.associateBy { it.key }
            share.components.forEach { CapabilityRules.validate(it);require(!it.builtin) }
            rules.forEach { rule -> CapabilityRules.resolve(rule) { ref -> definitions[ref.key] ?: BuiltinCapabilities.find(ref.id,ref.version) ?: error("分享缺少组件：${ref.key}") } }
            require(share.collections.size <= 100 && share.collections.all { it.name.isNotBlank() && it.name.length <= 64 && it.name !in listOf("全部","置顶") }) { "集合信息无效" }
            require(share.collections.map { it.name to it.command }.distinct().size == share.collections.size) { "集合名称重复" }
            ContextMenuSettings(entries=share.contextMenus).validate()
            val menus=menuDefinitions(rules,share.components,share.contextMenus)
            validateImages(rules, share.components, share.images)
            return ImportPreview("应弦分享", rules, share.collections, components=share.components,contextMenus=menus,images=share.images)
        }
        require("###------###" in text) { "无法识别分享格式" }
        val header = strict.parseToJsonElement(text.substringAfter("###------###").trim()).jsonObject
        val type = header.string("type")
        val issues = mutableListOf<String>()
        val groups = mutableListOf<CommandCollection>()
        val rules = when (type) {
            "da", "rule" -> listOf(convert(obj, type == "da", "", issues))
            "daSet", "ruleSet" -> {
                val command = type == "daSet"
                val name = obj.string("title").ifBlank { "导入集合" }
                groups += CommandCollection(name = name, command = command, description = obj.string("description"))
                val list = obj[if(command) "daList" else "ruleList"]?.jsonObject
                list?.array(if(command) "directActions" else "rules").orEmpty().map { convert(it.jsonObject, command, name, issues) }
            }
            else -> error("不支持的 ShortX 分享类型：$type")
        }
        if (issues.isEmpty()) runCatching { rules.forEach(Wire::validateRule) }
            .onFailure { issues += it.message ?: "内容校验失败" }
        return ImportPreview("ShortX 分享", rules.map { it.commandContent() }, groups, issues.distinct())
    }
    private fun validateImages(rules: List<RuleDefinition>, components: List<CapabilityDefinition>, images: List<ImageAsset>) {
        require(images.size <= 512 && images.map { it.sha256 }.distinct().size == images.size) { "图片资源重复或过多" }
        require(images.sumOf { it.data.length.toLong() } <= MAX_INPUT_BYTES) { "图片资源总量过大" }
        images.forEach(WallpaperAction::decodeAsset)
        require(WallpaperAction.references(rules, components) == images.map { it.sha256 }.toSet()) { "分享原图缺失或存在未引用资源" }
    }
    fun materialize(preview: ImportPreview): ImportPreview {
        require(preview.canImport) { "存在未支持内容" }
        require(preview.rules.map { it.id }.distinct().size==preview.rules.size) { "分享指令 ID 重复" }
        val menuIds=preview.contextMenus.associate { it.id to UUID.randomUUID().toString() }
        fun spec(value:TriggerSpec):TriggerSpec = if(value.provider!=ExternalTriggers.MENU)value else {
            val id=ExternalTriggers.text(value,"menuId")
            value.copy(configuration=value.configuration+(menuIds[id]?.let { mapOf("menuId" to JsonPrimitive(it)) } ?: emptyMap()))
        }
        val changed=preview.components.filter { it.trigger?.provider==ExternalTriggers.MENU }.associate { definition ->
            val template=ExternalTriggers.text(requireNotNull(definition.trigger),"menuId")
            val parameter=template.takeIf { it.startsWith("{{") && it.endsWith("}}") }?.removeSurrounding("{{","}}")
            definition.key to definition.copy(id=UUID.randomUUID().toString(),trigger=spec(definition.trigger),parameters=definition.parameters.map { field ->
                if(field.key!=parameter)field else field.copy(defaultValue=menuIds[(field.defaultValue as? JsonPrimitive)?.content]?.let(::JsonPrimitive) ?: field.defaultValue)
            })
        }.toMutableMap()
        fun trigger(value:TriggerInstance):TriggerInstance {
            val ref=value.component ?: return value.copy(spec=spec(value.spec))
            val definition=preview.components.find { it.key==ref.key } ?: return value
            if(definition.trigger?.provider!=ExternalTriggers.MENU)return value.copy(component=ref.copy(id=changed[ref.key]?.id ?: ref.id))
            val template=ExternalTriggers.text(requireNotNull(definition.trigger),"menuId")
            val parameter=template.takeIf { it.startsWith("{{") && it.endsWith("}}") }?.removePrefix("{{")?.removeSuffix("}}")
            val arguments=ref.arguments.toMutableMap()
            if(parameter!=null) {
                val old=(CapabilityRules.arguments(definition,ref.arguments)[parameter] as? JsonPrimitive)?.content
                menuIds[old]?.let { arguments[parameter]=JsonPrimitive(it) }
            }
            val next=changed.getValue(ref.key)
            return value.copy(component=ref.copy(id=next.id,arguments=arguments),spec=spec(value.spec))
        }
        val copies=preview.rules.associate { it.id to it.commandContent().duplicate().copy(name=it.name,group=it.group) }
        fun remap(node:ScriptNode):ScriptNode {
            val definition=node.component?.let { ref -> preview.components.find { it.key==ref.key } }
            val field=when(definition?.script?.provider) { ControlCapabilities.WAIT->"spec";ControlCapabilities.RULE_ENABLED->"ruleId";else->null }
            // A body-owned reference is remapped in the copied definition. Only project an
            // instance when the value is a declared argument; otherwise adding a native field
            // would create an unknown component argument. Include defaults before traversal so
            // an omitted structured argument cannot accidentally become an empty wait.
            val projected=if(node.provider.isEmpty() && field!=null && definition!!.parameters.any { it.key==field })
                node.copy(provider=requireNotNull(definition.script).provider,configuration=definition.script.configuration,
                    component=node.component!!.copy(arguments=CapabilityRules.arguments(definition,node.component.arguments))) else node
            var value = DialogCapabilities.mapSteps(NodeTree.mapChildren(projected) { n,_->remap(n) }) { step -> step.copy(commandId=copies[step.commandId]?.id ?: step.commandId) }
            value = ControlCapabilities.mapEvents(value, ::trigger)
            if (ControlCapabilities.providerOf(value) == ControlCapabilities.RULE_ENABLED) {
                val id = ControlCapabilities.text(value, "ruleId")
                copies[id]?.let { copy -> value = if (value.component != null) value.copy(component = value.component!!.copy(arguments = value.component!!.arguments + ("ruleId" to JsonPrimitive(copy.id))))
                    else value.copy(configuration = value.configuration + ("ruleId" to JsonPrimitive(copy.id)), boundParameters = value.boundParameters - "ruleId") }
            }
            value.component?.let { ref -> changed[ref.key]?.let { next -> value=value.copy(component=ref.copy(id=next.id)) } }
            return if(projected!==node)value.copy(provider=node.provider)else value
        }
        // A component can contain another component or a saved rule reference. Re-identify only
        // definitions whose content changes, then propagate those references through the tree.
        for(pass in 0..16) {
            var progress=false
            preview.components.forEach { original ->
                val current=changed[original.key] ?: original
                val provider=original.script?.provider
                val parameters=current.parameters.map { field ->
                    val raw=field.defaultValue as? JsonPrimitive
                    when {
                        provider==ControlCapabilities.RULE_ENABLED && field.key=="ruleId" ->
                            copies[raw?.content]?.let { field.copy(defaultValue=JsonPrimitive(it.id)) } ?: field
                        provider==ControlCapabilities.WAIT && field.key=="spec" && raw?.isString==true && raw.content.isNotBlank() -> {
                            val holder=ScriptNode(provider=ControlCapabilities.WAIT,configuration=mapOf("spec" to raw))
                            field.copy(defaultValue=JsonPrimitive(Wire.json.encodeToString(ControlCapabilities.parseWait(remap(holder)))))
                        }
                        else -> field
                    }
                }
                val mapped=current.copy(script=current.script?.let(::remap),parameters=parameters)
                if(mapped!=current) { changed[original.key]=mapped.copy(id=changed[original.key]?.id ?: UUID.randomUUID().toString());progress=true }
            }
            if(!progress)break
            check(pass<16) { "组件引用超过 16 层" }
        }
        return preview.copy(rules = preview.rules.map { copies.getValue(it.id).let { copy -> copy.copy(actions=copy.actions.map(::remap),conditions=copy.conditions.map(::remap),triggers=copy.triggers?.map(::trigger)) } },
            collections = preview.collections.map { it.copy(id = UUID.randomUUID().toString()) },
            components=preview.components.map { changed[it.key] ?: it },contextMenus=preview.contextMenus.map { it.copy(id=menuIds.getValue(it.id)) })
    }
    private fun menuDefinitions(rules:List<RuleDefinition>,components:List<CapabilityDefinition>,available:List<ContextMenuEntry>):List<ContextMenuEntry> {
        val definitions=components.associateBy { it.key }
        fun resolvedSpecs(rule:RuleDefinition):List<TriggerSpec> {
            val resolved=CapabilityRules.resolve(rule) { ref -> definitions[ref.key] ?: BuiltinCapabilities.find(ref.id,ref.version) ?: error("分享缺少组件：${ref.key}") }
            return ControlCapabilities.allEvents(resolved).map { it.spec }
        }
        val specs=rules.flatMap(::resolvedSpecs)
        val standalone=components.mapNotNull { definition -> definition.trigger?.takeIf { it.provider==ExternalTriggers.MENU }?.let { template ->
            val id=ExternalTriggers.text(template,"menuId")
            if(id.startsWith("{{") && id.endsWith("}}")) {
                val field=definition.parameters.find { it.key==id.removeSurrounding("{{","}}") }
                (field?.defaultValue as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { template.copy(configuration=template.configuration+("menuId" to JsonPrimitive(it))) }
            } else template
        } }
        val nested=components.filter { it.script!=null }.flatMap { definition ->
            val fragment=ScriptNode(component=CapabilityRef(definition.id,definition.version))
            // A required component parameter may have no default. Its instances above supply
            // the concrete values; an unresolved standalone template is not an executable row.
            if(definition.parameters.any { it.required && (it.defaultValue==JsonNull || (it.defaultValue as? JsonPrimitive)?.contentOrNull=="") }) emptyList()
            else resolvedSpecs(RuleDefinition(hook=null,conditions=if(definition.kind==CapabilityKind.CONDITION)listOf(fragment)else emptyList(),
                actions=if(definition.kind==CapabilityKind.ACTION)listOf(fragment)else emptyList()))
        }
        val result=(specs+standalone+nested).filter { it.provider==ExternalTriggers.MENU }.map { spec ->
            val id=ExternalTriggers.text(spec,"menuId")
            available.find { it.id==id } ?: ContextMenuEntry(id,ExternalTriggers.text(spec,"menuTitle"))
        }.distinctBy { it.id }
        ContextMenuSettings(entries=result).validate()
        return result
    }
    private fun convert(obj: JsonObject, command: Boolean, group: String, issues: MutableList<String>): RuleDefinition {
        val name = obj.string("title").ifBlank { "未命名指令" }
        fun issue(s: String) { issues += "$name：$s" }
        val metadata = setOf("actions","conditions","facts","id","title","description","icon","iconColor","lastUpdateTime","createTime","author","versionCode","requireMinShortXProtoVersion","directActionSetId","ruleSetId","isEnabled","condOp","conflictPolicy","asyncMode","actionAsyncMode")
        obj.filterKeys { it !in metadata }.forEach { (k,v) -> if (!v.emptyValue()) issue("未支持选项 $k") }
        // These policies cannot be silently changed to the engine's SkipNew / sequential semantics.
        if (obj.string("conflictPolicy") !in listOf("ConflictStrategy_SkipNew", "2")) issue("并发策略仅支持 SkipNew")
        if (obj.string("asyncMode") !in listOf("", "0", "AsyncMode_Async")) issue("不支持同步触发模式")
        if (obj.string("actionAsyncMode") !in listOf("", "0", "ActionAsyncMode_Sync")) issue("不支持并行动作")
        val op = obj.string("condOp")
        if (!command && op !in listOf("", "0", "1", "ALL", "ANY")) issue("不支持条件组合 $op")
        val conditions = if(command) emptyList() else obj.array("conditions").mapIndexed { i,x -> node(x.jsonObject, true, "$name / 条件 ${i+1}", issues) }
        val actions = obj.array("actions").mapIndexed { i,x -> node(x.jsonObject, false, "$name / 动作 ${i+1}", issues) }
        val hook = if (command) null else {
            val facts = obj.array("facts")
            if (facts.size != 1) { issue("仅支持一个 Method Hook 触发器"); HookSpec() }
            else hook(facts.single().jsonObject, name, issues)
        }
        return RuleDefinition(name = name, description = obj.string("description"), hook = hook, enabled = false,
            icon = obj.string("icon").ifBlank { "code" }, color = obj.string("iconColor").ifBlank { "blue" }, group = group,
            conditions = conditions, actions = actions, conditionMode = if(op in listOf("ANY", "1")) ConditionMode.ANY else ConditionMode.ALL)
    }
    private fun node(obj: JsonObject, condition: Boolean, path: String, issues: MutableList<String>): ScriptNode {
        val kind = obj.string("@type").substringAfterLast('.').substringAfterLast('/')
        if(kind in ShortXVariableImport.kinds)return try{ShortXVariableImport.node(obj,condition)}catch(e:Exception){issues+="$path：${e.message}";ScriptNode(source="false")}
        val allowed = if(condition) setOf("MatchJS","MatchMVEL","True","False") else setOf("ExecuteJS","ExecuteMVEL","ShellCommand","NoAction")
        if(kind !in allowed) issues += "$path：不支持 $kind"
        val language = when(kind) { "MatchMVEL","ExecuteMVEL" -> Language.MVEL; "ShellCommand" -> Language.SHELL; else -> Language.JS }
        val keys = setOf("@type","expression","command","context","customContextDataKey","actionOnError","isDisabled","isInvert","note","id","singleShot")
        obj.filterKeys { it !in keys }.forEach { (k,v) -> if(!v.emptyValue()) issues += "$path：未支持 $k" }
        val threadName = obj.string("context").substringAfterLast('_')
        val thread = when(threadName) { "", "Default", "0" -> ScriptThread.Default; "IO", "1" -> ScriptThread.IO; "UI", "2" -> ScriptThread.UI; else -> { issues += "$path：未知线程 $threadName"; ScriptThread.Default } }
        val renames = obj["customContextDataKey"]?.jsonObject?.array("keys").orEmpty()
        val output = if(renames.isEmpty()) "" else {
            val expected = when(language) { Language.JS -> "jsRet"; Language.MVEL -> "mvelRet"; Language.SHELL -> "shellOut" }
            if(renames.size != 1 || renames.single().jsonObject.string("key") != expected) {
                issues += "$path：不支持的输出变量映射"; ""
            } else renames.single().jsonObject.string("value")
        }
        val error = obj.string("actionOnError")
        if(error !in listOf("", "Continue", "Break", "0", "1")) issues += "$path：未知错误处理方式"
        val source = when(kind) { "True", "NoAction" -> "true;"; "False" -> "false;"; "ShellCommand" -> obj.string("command"); else -> obj.string("expression") }
        return ScriptNode(language = language, source = source, enabled = !obj.bool("isDisabled"), invert = obj.bool("isInvert"),
            thread = thread, singleShot = obj.bool("singleShot"), outputKey = output, continueOnError = !condition && error in listOf("", "Continue", "0"))
    }
    private fun hook(obj: JsonObject, name: String, issues: MutableList<String>): HookSpec {
        fun issue(s: String) { issues += "$name / 触发器：$s" }
        if(obj.string("@type").substringAfterLast('.').substringAfterLast('/') != "MethodHook") issue("仅支持 Method Hook")
        val keys = setOf("@type","packageName","className","methodName","beforeMethod","constraint","lifecycle","id","note","expressions")
        obj.filterKeys { it !in keys }.forEach { (k,v) -> if(!v.emptyValue()) issue("未支持 $k") }
        val pkg = obj.string("packageName")
        if(pkg.isBlank())issue("包名不能为空")
        if(obj.string("lifecycle") !in listOf("","2","LoadedPackage"))issue("仅支持 LoadedPackage 生命周期")
        var params = obj.array("constraint").map { it.jsonObject }.firstOrNull { it.string("@type").endsWith("/MethodHookConstraintParamsType") }
            ?.array("type")?.map { it.jsonPrimitive.content }.orEmpty()
        var returnType = ""
        obj.array("constraint").forEach { value ->
            val c = value.jsonObject
            when(c.string("@type").substringAfterLast('.').substringAfterLast('/')) {
                "MethodHookConstraintParamsType" -> params = c.array("type").map { it.jsonPrimitive.content }
                "MethodHookConstraintParamsCount" -> if(c.string("count").toIntOrNull() != params.size) issue("参数数量约束需要明确的参数类型")
                "MethodHookConstraintReturnType" -> returnType = c.string("type")
                else -> issue("不支持约束 ${c.string("@type").substringAfterLast('.')}")
            }
        }
        if(returnType.isBlank()) issue("需要明确的方法返回类型")
        val expressions=obj.array("expressions").map{value->val expression=value.jsonObject
            expression.filterKeys{it !in setOf("expressionMVEL","contextKey")}.forEach{(key,v)->if(!v.emptyValue())issue("表达式未支持 $key")}
            HookExpression(expression.string("expressionMVEL"),expression.string("contextKey"))}
        return HookSpec(packageName = pkg, processName=if(pkg=="android")"system_server" else pkg,className = obj.string("className"), methodName = obj.string("methodName"),
            parameterTypes = params, returnType = returnType, phase = if(obj.bool("beforeMethod")) Phase.BEFORE else Phase.AFTER,
            mode=if(expressions.isEmpty())HookMode.OBSERVE else HookMode.MUTATE,expressions=expressions,callbackBudgetMs=0)
    }
    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.content.orEmpty()
    private fun JsonObject.bool(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true
    private fun JsonObject.array(key: String) = (get(key) as? JsonArray)?.toList().orEmpty()
    private fun JsonElement.emptyValue(): Boolean = when(this) {
        JsonNull -> true; is JsonArray -> isEmpty(); is JsonObject -> values.all { it.emptyValue() }
        is JsonPrimitive -> content in listOf("", "false", "0")
    }
}
