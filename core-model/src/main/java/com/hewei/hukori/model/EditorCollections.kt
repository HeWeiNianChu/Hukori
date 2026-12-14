package com.hewei.hukori.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.util.UUID

private fun intentExtraTypeLabel(raw: String): String = when (raw) {
    IntentExtraType.STRING.name -> "文本"
    IntentExtraType.BOOLEAN.name -> "布尔"
    IntentExtraType.INT.name -> "整数"
    IntentExtraType.LONG.name -> "长整数"
    IntentExtraType.FLOAT.name -> "小数"
    IntentExtraType.DOUBLE.name -> "双精度"
    IntentExtraType.STRING_ARRAY.name -> "文本数组"
    IntentExtraType.BOOLEAN_ARRAY.name -> "布尔数组"
    IntentExtraType.INT_ARRAY.name -> "整数数组"
    IntentExtraType.LONG_ARRAY.name -> "长整数数组"
    IntentExtraType.FLOAT_ARRAY.name -> "小数数组"
    IntentExtraType.DOUBLE_ARRAY.name -> "双精度数组"
    else -> raw
}

/** Stable editor addresses use identities, never array offsets or user-facing labels. */
object EditorCollections {
    enum class Type(val title: String, val limit: Int) {
        INTENT_EXTRA("Extra",64),
        HTTP_REQUEST("HTTP 请求",64), HTTP_FIELD("请求字段",128), HTTP_PART("表单部分",32), HTTP_OUTPUT("响应变量",128), DOWNLOAD_OUTPUT("下载变量",128),
        KEY_MEMBER("按键",8), KEY_STEP("按键步骤",16),
        FIELD("字段",64), ITEM("选项",10000), BUTTON("按钮",16), STEP("后续动作",64),
        MESSAGE("消息",50), NOTIFICATION_BUTTON("通知按钮",3), BRANCH("分支",64),
        CONDITION("条件",64), ACTION("动作",64), EVENT("事件",32), PARAMETER("参数",32), EXPRESSION("同步表达式",32),
    }
    data class Entry(val id: String, val value: JsonObject, val type: Type) {
        val name: String get() = if(type==Type.BRANCH) value.text("name") else value["editor"]?.jsonObject?.text("name").orEmpty()
        val typeHint: String get() = when(type) {
            Type.INTENT_EXTRA -> intentExtraTypeLabel(value.text("type")) + " / " + value.text("key")
            Type.HTTP_REQUEST -> value.text("method")+" / "+value.text("url").ifBlank { "请求地址" }
            Type.HTTP_FIELD -> value.text("name").ifBlank { "请求字段" }
            Type.HTTP_PART -> value.text("name").ifBlank { "表单部分" }
            Type.HTTP_OUTPUT -> runCatching { HukoriHttpOutputField.valueOf(value.text("field")).label }.getOrDefault("响应变量")+" / "+value.text("name")
            Type.DOWNLOAD_OUTPUT -> runCatching { HukoriDownloadOutputField.valueOf(value.text("field")).label }.getOrDefault("下载变量")+" / "+value.text("name")
            Type.KEY_MEMBER -> KeyTriggers.label(Wire.json.decodeFromJsonElement<KeyMember>(value).button)
            Type.KEY_STEP -> Wire.json.decodeFromJsonElement<KeyChord>(value).members.joinToString(" + ") {KeyTriggers.label(it.button)}.ifBlank {"按键步骤"}
            Type.FIELD -> "${runCatching{DialogFieldKind.valueOf(value.text("kind")).title}.getOrDefault("字段")} / ${value.text("key")}"
            Type.ITEM -> value.text("title").ifBlank { type.title }
            Type.BUTTON, Type.NOTIFICATION_BUTTON -> value.text("label").ifBlank { type.title }
            Type.MESSAGE -> value.text("sender").ifBlank { "自己" }
            Type.BRANCH -> "${value["block"]?.jsonObject?.get("actions")?.jsonArray?.size ?: 0} 个动作"
            Type.CONDITION -> if(value["node"] is JsonObject) "条件" else "条件组合"
            Type.STEP -> if(value["node"] is JsonObject) "内嵌动作" else "执行已有指令"
            Type.ACTION -> value.text("provider").ifBlank { value.text("language") }
            Type.EVENT -> runCatching { Wire.json.decodeFromJsonElement<TriggerInstance>(value).spec.displaySummary() }.getOrElse { Wire.json.decodeFromJsonElement<TriggerInstance>(value).spec.provider }
            Type.PARAMETER -> value.text("key")
            Type.EXPRESSION -> "MVEL / "+value.text("contextKey").ifBlank{"不保存结果"}
        }
        val title: String get() = name.ifBlank { when(type) {
            Type.FIELD,Type.PARAMETER -> value.text("label").ifBlank{value.text("key")}.ifBlank{type.title}
            Type.INTENT_EXTRA -> value.text("key").ifBlank { type.title }
            Type.HTTP_OUTPUT, Type.DOWNLOAD_OUTPUT -> value.text("name").ifBlank { type.title }
            Type.BRANCH -> type.title
            else -> typeHint
        } }
        /** High-signal subtitle for single-line collection rows; avoids echoing the title verbatim. */
        val summary: String get() = when (type) {
            Type.ITEM -> {
                val parts = mutableListOf<String>()
                val desc = value.text("description").trim()
                if (desc.isNotBlank()) parts += desc
                val itemVal = value["value"]
                val valText = when {
                    itemVal == null || itemVal == JsonNull -> ""
                    itemVal is JsonPrimitive && itemVal.isString -> itemVal.content
                    else -> itemVal.toString()
                }
                if (valText.isNotBlank() && valText != value.text("title")) parts += "值: $valText"
                if (value["selected"]?.jsonPrimitive?.booleanOrNull == true) parts += "默认选中"
                val stepCount = (value["actions"] as? JsonArray)?.size ?: 0
                if (stepCount > 0) parts += "$stepCount 个后续动作"
                if (enabled == false) parts += "不可选"
                parts.joinToString(" / ")
            }
            Type.BUTTON -> {
                val parts = mutableListOf<String>()
                parts += if (value["submit"]?.jsonPrimitive?.booleanOrNull == true) "提交结果" else "关闭弹窗"
                val stepCount = (value["actions"] as? JsonArray)?.size ?: 0
                if (stepCount > 0) parts += "$stepCount 个后续动作"
                parts.joinToString(" / ")
            }
            Type.FIELD -> {
                val parts = mutableListOf<String>()
                parts += runCatching { DialogFieldKind.valueOf(value.text("kind")).title }.getOrDefault("字段")
                val keyText = value.text("key")
                if (keyText.isNotBlank()) parts += keyText
                if (value["required"]?.jsonPrimitive?.booleanOrNull == true) parts += "必填"
                val optCount = (value["options"] as? JsonArray)?.size ?: 0
                if (optCount > 0) parts += "$optCount 个选项"
                parts.joinToString(" / ")
            }
            Type.INTENT_EXTRA -> {
                val parts = listOf(intentExtraTypeLabel(value.text("type")), value.text("value").trim().take(60)).filter(String::isNotBlank)
                parts.joinToString(" / ")
            }
            Type.HTTP_REQUEST -> {
                val parts = mutableListOf<String>()
                val methodUrl = listOf(value.text("method"), value.text("url").ifBlank { "未填写地址" }).filter(String::isNotBlank).joinToString(" ")
                if (methodUrl.isNotBlank()) parts += methodUrl
                if (enabled == false) parts += "已停用"
                parts.joinToString(" / ")
            }
            Type.HTTP_FIELD -> {
                val parts = mutableListOf<String>()
                val fieldVal = value.text("value").trim().take(80)
                if (fieldVal.isNotBlank()) parts += fieldVal
                if (value["sensitive"]?.jsonPrimitive?.booleanOrNull == true) parts += "敏感"
                if (enabled == false) parts += "已停用"
                parts.joinToString(" / ")
            }
            Type.HTTP_PART -> {
                val parts = mutableListOf<String>()
                parts += if (value["file"]?.jsonPrimitive?.booleanOrNull == true) "文件" else "文本"
                val content = value.text("fileName").ifBlank { value.text("value") }.trim().take(60)
                if (content.isNotBlank()) parts += content
                if (enabled == false) parts += "已停用"
                parts.joinToString(" / ")
            }
            Type.HTTP_OUTPUT -> {
                val field = runCatching { HukoriHttpOutputField.valueOf(value.text("field")).label }.getOrDefault("响应变量")
                val pointer = value.text("pointer").takeIf { it.isNotBlank() && value.text("field") == HukoriHttpOutputField.JSON_POINTER.name }
                listOfNotNull(field, pointer).joinToString(" / ")
            }
            Type.DOWNLOAD_OUTPUT -> runCatching { HukoriDownloadOutputField.valueOf(value.text("field")).label }.getOrDefault("下载变量")
            Type.MESSAGE -> {
                val parts = mutableListOf<String>()
                val text = value.text("text").trim().take(80)
                if (text.isNotBlank()) parts += text
                if (value["outgoing"]?.jsonPrimitive?.booleanOrNull == true) parts += "自己发出"
                parts.joinToString(" / ")
            }
            Type.NOTIFICATION_BUTTON -> {
                val parts = mutableListOf<String>()
                if (value["reply"]?.jsonPrimitive?.booleanOrNull == true) parts += "直接回复"
                val stepCount = (value["actions"] as? JsonArray)?.size ?: 0
                if (stepCount > 0) parts += "$stepCount 个后续动作"
                parts.joinToString(" / ")
            }
            Type.STEP -> if (value["node"] is JsonObject) {
                val enabledState = if (enabled == false) " / 已停用" else ""
                "内嵌动作$enabledState"
            } else {
                val cmdId = value.text("commandId").ifBlank { "未选择指令" }
                "绑定已有指令 / $cmdId"
            }
            else -> typeHint + (if (enabled == false) " / 已停用" else "")
        }
        val enabled: Boolean? get() = when(type) {
            Type.HTTP_REQUEST, Type.HTTP_FIELD, Type.HTTP_PART, Type.BRANCH, Type.ACTION, Type.ITEM, Type.EVENT -> value["enabled"]?.jsonPrimitive?.booleanOrNull
            Type.CONDITION, Type.STEP -> (value["node"] as? JsonObject)?.get("enabled")?.jsonPrimitive?.booleanOrNull
            else -> null
        }
        val invert: Boolean? get() = if(type==Type.CONDITION) ((value["node"] as? JsonObject) ?: value)["invert"]?.jsonPrimitive?.booleanOrNull else null
    }
    private fun JsonObject.text(key:String)=(get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun key(value:JsonElement):String = value.jsonObject.let { it.text("editorId").ifBlank { it.text("id") } }
    private fun parts(address:String)=address.split('/').filter(String::isNotEmpty)
    private fun select(root:JsonElement, path:List<String>):JsonElement = if(path.isEmpty())root else {
        val child=when(root) {
            is JsonObject -> root[path.first()]
            is JsonArray -> root.singleOrNull { key(it)==path.first() }
            else -> null
        } ?: error("条目已移除，请返回后重新打开")
        select(child,path.drop(1))
    }
    private fun replace(root:JsonElement,path:List<String>,value:JsonElement):JsonElement {
        if(path.isEmpty())return value
        val part=path.first();val tail=path.drop(1)
        return when(root) {
            is JsonObject -> { check(part in root) { "配置分组已移除" };JsonObject(root+(part to replace(root.getValue(part),tail,value))) }
            is JsonArray -> { check(root.count { key(it)==part }==1) { "条目已移除或标识重复" };JsonArray(root.map { if(key(it)==part)replace(it,tail,value) else it }) }
            else -> error("配置路径无效")
        }
    }
    fun type(trigger:TriggerInstance,address:String):Type {
        require(KeyTriggers.providerOf(trigger) in KeyTriggers.ids)
        val path=parts(address)
        return when {
            path==listOf("steps") -> Type.KEY_STEP
            path.size==3 && path.first()=="steps" && path.last()=="members" -> Type.KEY_MEMBER
            else -> error("未知按键集合：$address")
        }
    }
    fun entries(trigger:TriggerInstance,address:String):List<Entry> {
        val type=type(trigger,address)
        return select(Wire.json.encodeToJsonElement(KeyTriggers.parse(KeyTriggers.effectiveSpec(trigger))),parts(address)).jsonArray.map {Entry(key(it),it.jsonObject,type)}
    }
    fun set(trigger:TriggerInstance,address:String,values:List<JsonObject>):TriggerInstance {
        val type=type(trigger,address)
        require(values.size<=type.limit) {"${type.title}最多 ${type.limit} 项"}
        require(values.map(::key).let {it.all(String::isNotBlank) && it.distinct().size==it.size}) {"集合标识重复"}
        val removed=entries(trigger,address).map{it.id}.toSet()-values.map(::key).toSet()
        val root=Wire.json.encodeToJsonElement(KeyTriggers.parse(KeyTriggers.effectiveSpec(trigger)))
        val config=Wire.json.decodeFromJsonElement<KeyTriggerConfiguration>(replace(root,parts(address),JsonArray(values)))
        return KeyTriggers.write(trigger,config).copy(editor=trigger.editor.copy(collections=trigger.editor.collections.filterKeys {path->removed.none{path.startsWith("$address/$it/")}}))
    }
    fun update(trigger:TriggerInstance,address:String,id:String,value:JsonObject):TriggerInstance {
        require(key(value)==id) {"编辑标识不可更改"}
        val rows=entries(trigger,address);check(rows.any{it.id==id}) {"条目已移除"}
        return set(trigger,address,rows.map {if(it.id==id)value else it.value})
    }
    fun copyEntry(trigger:TriggerInstance,address:String,id:String):TriggerInstance {
        val rows=entries(trigger,address);val source=rows.first{it.id==id};val copy=duplicate(source,rows)
        val oldPrefix="$address/$id/";val newPrefix="$address/${key(copy)}/"
        val names=trigger.editor.collections.filterKeys {it.startsWith(oldPrefix)}.mapKeys {(path,_)->newPrefix+path.removePrefix(oldPrefix)}
        return set(trigger,address,rows.map{it.value}+copy).let {it.copy(editor=it.editor.copy(collections=it.editor.collections+names))}
    }
    fun validateDraft(trigger:TriggerInstance,address:String) {
        val rows=entries(trigger,address)
        require(rows.size<=type(trigger,address).limit)
        require(rows.all{it.name.length<=256} && trigger.editor.collections.values.all{it.length<=256}) {"编辑名称最多256字"}
        KeyTriggers.validateStructure(KeyTriggers.parse(KeyTriggers.effectiveSpec(trigger)))
    }
    fun type(node:ScriptNode,address:String):Type {
        if(HukoriNetworkActions.providerOf(node) in HukoriNetworkActions.providers) {
            val path=parts(address)
            if(path==listOf("requests") && HukoriNetworkActions.providerOf(node)==HukoriNetworkActions.HTTP)return Type.HTTP_REQUEST
            if(path==listOf("outputs") && HukoriNetworkActions.providerOf(node)==HukoriNetworkActions.DOWNLOAD)return Type.DOWNLOAD_OUTPUT
            require(path.firstOrNull() in setOf("requests","request")) { "未知网络集合地址" }
            return when(path.last()) { "query","headers","fields"->Type.HTTP_FIELD; "parts"->Type.HTTP_PART; "outputs"->Type.HTTP_OUTPUT; else->error("未知网络集合：$address") }
        }
        return when(parts(address).last()) {
        "extras" -> Type.INTENT_EXTRA
        "members" -> { require(KeyChordAction.providerOf(node) == KeyChordAction.PROVIDER && address == "members"); Type.KEY_MEMBER }
        "fields" -> Type.FIELD
        "items","options" -> Type.ITEM
        "buttons" -> if(NotificationSpecs.providerOf(node) in NotificationSpecs.publishers)Type.NOTIFICATION_BUTTON else Type.BUTTON
        "messages" -> Type.MESSAGE
        "branches" -> Type.BRANCH
        "children" -> Type.CONDITION
        "wakeEvents", "quitEvents" -> Type.EVENT
        "actions" -> if(FlowCapabilities.providerOf(node) in FlowCapabilities.providers || ExecutionDomains.providerOf(node)==ExecutionDomains.ACTION)Type.ACTION else Type.STEP
        "bodyActions" -> Type.STEP
        else -> error("未知集合：$address")
        }
    }
    fun limit(node:ScriptNode,address:String):Int = if(type(node,address)==Type.STEP && NotificationSpecs.providerOf(node) in NotificationSpecs.publishers)32 else type(node,address).limit
    fun spec(node:ScriptNode):JsonObject = when {
        KeyChordAction.providerOf(node) == KeyChordAction.PROVIDER -> Wire.json.encodeToJsonElement(KeyChordAction.parse(node)).jsonObject
        ApplicationServices.provider(node) in ApplicationServices.intentActions -> Wire.json.encodeToJsonElement(ApplicationServices.extras(node)).jsonObject
        HukoriNetworkActions.providerOf(node)==HukoriNetworkActions.HTTP -> Wire.json.encodeToJsonElement(HukoriNetworkActions.http(node)).jsonObject
        HukoriNetworkActions.providerOf(node)==HukoriNetworkActions.DOWNLOAD -> Wire.json.encodeToJsonElement(HukoriNetworkActions.download(node)).jsonObject
        DialogCapabilities.providerOf(node) in DialogCapabilities.providers -> Wire.json.encodeToJsonElement(DialogCapabilities.editorIds(DialogCapabilities.parse(node))).jsonObject
        NotificationSpecs.providerOf(node) in NotificationSpecs.publishers -> Wire.json.encodeToJsonElement(NotificationSpecs.editorIds(NotificationSpecs.parse(node))).jsonObject
        ExecutionDomains.providerOf(node) in ExecutionDomains.providers -> Wire.json.encodeToJsonElement(ExecutionDomains.parse(node)).jsonObject
        FlowCapabilities.providerOf(node) in FlowCapabilities.providers -> Wire.json.encodeToJsonElement(FlowCapabilities.parse(node)).jsonObject
        ControlCapabilities.providerOf(node) == ControlCapabilities.WAIT -> Wire.json.encodeToJsonElement(ControlCapabilities.parseWait(node)).jsonObject
        else -> error("此节点没有可管理的集合")
    }
    private fun withSpec(node:ScriptNode,value:JsonObject):ScriptNode = when {
        KeyChordAction.providerOf(node) == KeyChordAction.PROVIDER -> KeyChordAction.withSpec(node, Wire.json.decodeFromJsonElement(value))
        ApplicationServices.provider(node) in ApplicationServices.intentActions -> ApplicationServices.withExtras(node, Wire.json.decodeFromJsonElement(value))
        HukoriNetworkActions.providerOf(node)==HukoriNetworkActions.HTTP -> HukoriNetworkActions.withConfiguration(node,HukoriNetworkActions.configuration(Wire.json.decodeFromJsonElement<HukoriHttpBatchSpec>(value)))
        HukoriNetworkActions.providerOf(node)==HukoriNetworkActions.DOWNLOAD -> HukoriNetworkActions.withConfiguration(node,HukoriNetworkActions.configuration(Wire.json.decodeFromJsonElement<HukoriDownloadSpec>(value)))
        DialogCapabilities.providerOf(node) in DialogCapabilities.providers -> {
            val config=DialogCapabilities.config(Wire.json.decodeFromJsonElement<DialogSpec>(value))
            if(node.component!=null)node.copy(component=node.component.copy(arguments=node.component.arguments+config))
            else node.copy(configuration=node.configuration+config,boundParameters=node.boundParameters-"spec")
        }
        NotificationSpecs.providerOf(node) in NotificationSpecs.publishers -> NotificationSpecs.withSpec(node,Wire.json.decodeFromJsonElement(value))
        ExecutionDomains.providerOf(node) in ExecutionDomains.providers -> ExecutionDomains.withSpec(node,Wire.json.decodeFromJsonElement(value))
        ControlCapabilities.providerOf(node) == ControlCapabilities.WAIT -> ControlCapabilities.withWait(node,Wire.json.decodeFromJsonElement(value))
        else -> FlowCapabilities.withSpec(node,Wire.json.decodeFromJsonElement(value))
    }
    fun entries(node:ScriptNode,address:String):List<Entry> {
        val type=type(node,address)
        return select(spec(node),parts(address)).jsonArray.map { Entry(key(it),it.jsonObject,type) }.also { entries ->
            require(entries.all { it.id.isNotBlank() } && entries.map { it.id }.distinct().size==entries.size) { "集合标识重复" }
        }
    }
    fun set(node:ScriptNode,address:String,values:List<JsonObject>):ScriptNode {
        val type=type(node,address)
        require(values.size<=limit(node,address)) { "${type.title}最多 ${limit(node,address)} 项" }
        require(values.map(::key).let { it.all(String::isNotBlank) && it.distinct().size==it.size }) { "集合标识重复" }
        val removed=entries(node,address).map{it.id}.toSet()-values.map(::key).toSet()
        val names=node.editor.collections.filterKeys{path->removed.none{path.startsWith("$address/$it/")}}
        var updated=replace(spec(node),parts(address),JsonArray(values)).jsonObject
        if(type==Type.MESSAGE) {
            val ids=values.map(::key).toSet()
            updated=JsonObject(updated+("invalidInputs" to JsonObject(updated["invalidInputs"]?.jsonObject.orEmpty().filterKeys{!it.startsWith("消息时间:") || it.substringAfter(':') in ids})))
        }
        return withSpec(node.copy(editor=node.editor.copy(collections=names)),updated)
    }
    fun update(node:ScriptNode,address:String,id:String,value:JsonObject):ScriptNode {
        val entries=entries(node,address);check(entries.any{it.id==id}) { "条目已移除" }
        require(key(value)==id) { "编辑标识不可更改" }
        return set(node,address,entries.map { if(it.id==id)value else it.value })
    }
    fun named(entry:Entry,name:String):JsonObject {
        require(name.length<=256) { "名称最多 256 字" }
        return if(entry.type==Type.BRANCH)JsonObject(entry.value+("name" to JsonPrimitive(name))) else
            JsonObject(entry.value+("editor" to JsonObject(entry.value["editor"]?.jsonObject.orEmpty()+("name" to JsonPrimitive(name)))))
    }
    fun toggle(entry:Entry,invert:Boolean=false):JsonObject {
        val property=if(invert)"invert" else "enabled"
        val nested=entry.type in setOf(Type.CONDITION,Type.STEP) && entry.value["node"] is JsonObject
        val target=if(nested)entry.value.getValue("node").jsonObject else entry.value
        val next=JsonObject(target+(property to JsonPrimitive(!(target[property]?.jsonPrimitive?.booleanOrNull ?: false))))
        return if(nested)JsonObject(entry.value+("node" to next))else next
    }
    fun newEntry(type:Type,existing:List<Entry>,group:Boolean=false):JsonObject {
        fun uuid()=UUID.randomUUID().toString()
        fun unique(prefix:String,property:String):String = generateSequence(1){it+1}.map { "$prefix$it" }.first { key->existing.none{it.value.text(property)==key} }
        return when(type) {
            Type.INTENT_EXTRA -> Wire.json.encodeToJsonElement(IntentExtra(key=unique("extra","key")))
            Type.HTTP_REQUEST -> Wire.json.encodeToJsonElement(newNetworkRequest(existing))
            Type.HTTP_FIELD -> Wire.json.encodeToJsonElement(HukoriHttpField())
            Type.HTTP_PART -> Wire.json.encodeToJsonElement(HukoriHttpPart())
            Type.HTTP_OUTPUT -> Wire.json.encodeToJsonElement(HukoriHttpOutput(name=unique("httpValue","name")))
            Type.DOWNLOAD_OUTPUT -> Wire.json.encodeToJsonElement(HukoriDownloadOutput(name=unique("downloadValue","name")))
            Type.KEY_MEMBER -> Wire.json.encodeToJsonElement(KeyMember())
            Type.KEY_STEP -> Wire.json.encodeToJsonElement(KeyChord())
            Type.FIELD -> Wire.json.encodeToJsonElement(DialogField(key=unique("input","key"),editorId=uuid()))
            Type.ITEM -> Wire.json.encodeToJsonElement(DialogItem(id=uuid(),editorId=uuid(),title="",value=JsonNull))
            Type.BUTTON -> Wire.json.encodeToJsonElement(DialogButton(id=uuid(),label="按钮",editorId=uuid()))
            Type.STEP -> Wire.json.encodeToJsonElement(if(group)DialogActionStep(commandId="请选择指令",editorId=uuid()) else DialogActionStep(node=ScriptNode(),editorId=uuid()))
            Type.MESSAGE -> Wire.json.encodeToJsonElement(NotificationMessage(timestamp=System.currentTimeMillis()))
            Type.NOTIFICATION_BUTTON -> Wire.json.encodeToJsonElement(NotificationButton(id=uuid()))
            Type.BRANCH -> Wire.json.encodeToJsonElement(FlowBranch())
            Type.CONDITION -> Wire.json.encodeToJsonElement(if(group)FlowCondition()else FlowCondition(node=ScriptNode()))
            Type.ACTION -> Wire.json.encodeToJsonElement(ScriptNode())
            Type.EVENT -> Wire.json.encodeToJsonElement(TriggerInstance(spec=BroadcastTriggers.newSpec()))
            Type.PARAMETER -> Wire.json.encodeToJsonElement(ParameterField(unique("param","key"),"参数",editorId=uuid()))
            Type.EXPRESSION -> Wire.json.encodeToJsonElement(HookExpression(editorId=uuid()))
        }.jsonObject
    }
    fun duplicate(entry:Entry,existing:List<Entry>):JsonObject {
        fun uuid()=UUID.randomUUID().toString()
        fun step(v:DialogActionStep)=v.copy(editorId=uuid(),node=v.node?.let(NodeTree::newInstance))
        fun item(v:DialogItem)=v.copy(editorId=uuid(),id=uuid(),actions=v.actions.map(::step))
        fun condition(v:FlowCondition):FlowCondition=v.copy(id=uuid(),node=v.node?.let(NodeTree::newInstance),children=v.children.map(::condition))
        val value=when(entry.type) {
            Type.INTENT_EXTRA -> Wire.json.decodeFromJsonElement<IntentExtra>(entry.value).let { extra ->
                val name=generateSequence(1){it+1}.map { "${extra.key.take(230)}_copy$it" }.first { n->existing.none{it.value.text("key")==n} }
                Wire.json.encodeToJsonElement(extra.copy(id=uuid(),key=name))
            }
            Type.HTTP_REQUEST -> Wire.json.encodeToJsonElement(newNetworkRequest(existing,Wire.json.decodeFromJsonElement(entry.value)))
            Type.HTTP_FIELD -> Wire.json.encodeToJsonElement(Wire.json.decodeFromJsonElement<HukoriHttpField>(entry.value).copy(id=uuid()))
            Type.HTTP_PART -> Wire.json.encodeToJsonElement(Wire.json.decodeFromJsonElement<HukoriHttpPart>(entry.value).copy(id=uuid()))
            Type.HTTP_OUTPUT -> Wire.json.decodeFromJsonElement<HukoriHttpOutput>(entry.value).let { f -> Wire.json.encodeToJsonElement(f.copy(id=uuid(),name=uniqueNetworkName(f.name,existing.map { it.value.text("name") }.toSet()))) }
            Type.DOWNLOAD_OUTPUT -> Wire.json.decodeFromJsonElement<HukoriDownloadOutput>(entry.value).let { f -> Wire.json.encodeToJsonElement(f.copy(id=uuid(),name=uniqueNetworkName(f.name,existing.map { it.value.text("name") }.toSet()))) }
            Type.KEY_MEMBER -> Wire.json.decodeFromJsonElement<KeyMember>(entry.value).let {Wire.json.encodeToJsonElement(it.copy(id=uuid()))}
            Type.KEY_STEP -> Wire.json.decodeFromJsonElement<KeyChord>(entry.value).let {Wire.json.encodeToJsonElement(it.copy(id=uuid(),members=it.members.map {member->member.copy(id=uuid())}))}
            Type.FIELD -> Wire.json.decodeFromJsonElement<DialogField>(entry.value).let { f ->
                val name=generateSequence(1){it+1}.map { "${f.key.take(50)}_copy$it" }.first{n->existing.none{it.value.text("key")==n}}
                Wire.json.encodeToJsonElement(f.copy(editorId=uuid(),key=name,options=f.options.map(::item)))
            }
            Type.ITEM -> Wire.json.encodeToJsonElement(item(Wire.json.decodeFromJsonElement(entry.value)))
            Type.BUTTON -> Wire.json.decodeFromJsonElement<DialogButton>(entry.value).let { Wire.json.encodeToJsonElement(it.copy(editorId=uuid(),id=uuid(),actions=it.actions.map(::step))) }
            Type.STEP -> Wire.json.encodeToJsonElement(step(Wire.json.decodeFromJsonElement(entry.value)))
            Type.MESSAGE -> Wire.json.decodeFromJsonElement<NotificationMessage>(entry.value).let { Wire.json.encodeToJsonElement(it.copy(id=uuid())) }
            Type.NOTIFICATION_BUTTON -> Wire.json.decodeFromJsonElement<NotificationButton>(entry.value).let { Wire.json.encodeToJsonElement(it.copy(id=uuid(),actions=it.actions.map(::step))) }
            Type.BRANCH -> Wire.json.encodeToJsonElement(FlowCapabilities.copyBranch(Wire.json.decodeFromJsonElement(entry.value)))
            Type.CONDITION -> Wire.json.encodeToJsonElement(condition(Wire.json.decodeFromJsonElement(entry.value)))
            Type.ACTION -> Wire.json.encodeToJsonElement(NodeTree.newInstance(Wire.json.decodeFromJsonElement(entry.value)))
            Type.EVENT -> Wire.json.decodeFromJsonElement<TriggerInstance>(entry.value).let { Wire.json.encodeToJsonElement(it.copy(id=uuid())) }
            Type.EXPRESSION -> Wire.json.decodeFromJsonElement<HookExpression>(entry.value).let{Wire.json.encodeToJsonElement(it.copy(editorId=uuid()))}
            Type.PARAMETER -> Wire.json.decodeFromJsonElement<ParameterField>(entry.value).let { f ->
                val name=generateSequence(1){it+1}.map { "${f.key.take(50)}_copy$it" }.first{n->existing.none{it.value.text("key")==n}}
                Wire.json.encodeToJsonElement(f.copy(editorId=uuid(),key=name))
            }
        }.jsonObject
        val suffix=" 副本"
        val title=entry.title
        var end=minOf(title.length,256-suffix.length)
        // Keep the copy within the editor-name limit without cutting a Unicode surrogate pair.
        if(end>0 && end<title.length && Character.isHighSurrogate(title[end-1]) && Character.isLowSurrogate(title[end]))end--
        return named(entry.copy(value=value),title.substring(0,end)+suffix)
    }
    private fun uniqueNetworkName(base:String,used:Set<String>):String =
        if(base !in used)base else generateSequence(2){it+1}.map { "${base.take(50)}_$it" }.first { it !in used }
    private fun newNetworkRequest(existing:List<Entry>,source:HukoriHttpRequestSpec=HukoriHttpRequestSpec()):HukoriHttpRequestSpec {
        val used=existing.flatMap { Wire.json.decodeFromJsonElement<HukoriHttpRequestSpec>(it.value).outputs }.map { it.name }.toMutableSet()
        fun uuid()=UUID.randomUUID().toString()
        return source.copy(id=uuid(),query=source.query.map { it.copy(id=uuid()) },headers=source.headers.map { it.copy(id=uuid()) },
            body=source.body.copy(fields=source.body.fields.map { it.copy(id=uuid()) },parts=source.body.parts.map { it.copy(id=uuid()) }),
            outputs=source.outputs.map { val name=uniqueNetworkName(it.name,used);used+=name;it.copy(id=uuid(),name=name) })
    }
    fun copyEntry(node:ScriptNode,address:String,id:String):ScriptNode {
        val rows=entries(node,address);val source=rows.first{it.id==id};val copy=duplicate(source,rows)
        val remap=mutableMapOf<String,String>()
        fun identities(a:JsonElement,b:JsonElement) {
            if(a is JsonObject && b is JsonObject) {
                for(property in listOf("editorId","id")) {
                    val old=a.text(property);val new=b.text(property)
                    if(old.isNotBlank() && new.isNotBlank() && old!=new)remap[old]=new
                }
                a.forEach{(key,v)->b[key]?.let{identities(v,it)}}
            } else if(a is JsonArray && b is JsonArray)a.zip(b).forEach{(x,y)->identities(x,y)}
        }
        identities(source.value,copy)
        val names=node.editor.collections.filterKeys{it.startsWith("$address/$id/")}.mapKeys{(path,_)->
            "$address/"+path.removePrefix("$address/").split('/').joinToString("/"){remap[it] ?: it}
        }
        return set(node,address,rows.map{it.value}+copy).let{it.copy(editor=it.editor.copy(collections=it.editor.collections+names))}
    }
    fun previewSummary(entries: List<Entry>, maxItems: Int = 3, labelOf: (Entry) -> String = { it.title }): String {
        if (entries.isEmpty()) return ""
        val labels = entries.take(maxItems).map(labelOf).filter(String::isNotBlank)
        if (labels.isEmpty()) return ""
        val head = labels.joinToString("、")
        return if (entries.size > maxItems) "$head 等" else head
    }

    /** Parse newline-separated quick-add lines ("名称" or "名称=返回值") into fresh DialogItem JSON objects. */
    fun parseBulkItems(rawText: String, existingCount: Int): List<JsonObject> {
        val lines = rawText.lines().map(String::trim).filter(String::isNotEmpty)
        return lines.mapIndexed { index, line ->
            val sep = line.indexOf('=').takeIf { it > 0 }
            val title = (if (sep != null) line.substring(0, sep).trim() else line).ifBlank { "选项 ${existingCount + index + 1}" }
            val valueText = if (sep != null) line.substring(sep + 1).trim() else title
            Wire.json.encodeToJsonElement(
                DialogItem(
                    id = UUID.randomUUID().toString(),
                    editorId = UUID.randomUUID().toString(),
                    title = title,
                    value = JsonPrimitive(valueText),
                ),
            ).jsonObject
        }
    }

    fun insertEntry(node: ScriptNode, address: String, value: JsonObject, index: Int): ScriptNode {
        val rows = entries(node, address).map { it.value }.toMutableList()
        val at = index.coerceIn(0, rows.size)
        rows.add(at, value)
        return set(node, address, rows)
    }

    fun validateDraft(node:ScriptNode,address:String) {
        if(KeyChordAction.providerOf(node) == KeyChordAction.PROVIDER) KeyChordAction.validateStructure(KeyChordAction.parse(node))
        val rows=entries(node,address)
        require(rows.size<=limit(node,address))
        rows.forEach { require(it.name.length<=256) { "名称最多 256 字" } }
        node.editor.collections.values.forEach { require(it.length<=256) { "分组名称最多 256 字" } }
        if(type(node,address)==Type.INTENT_EXTRA) ApplicationServices.validateExtras(ApplicationServices.extras(node), deferred=true)
        if(type(node,address) in setOf(Type.HTTP_OUTPUT,Type.DOWNLOAD_OUTPUT)) {
            val names=rows.map { it.value.text("name") };names.forEach(ContextOutputNames::checkName)
            require(names.distinct().size==names.size) { "输出变量名称重复" }
            if(type(node,address)==Type.HTTP_OUTPUT)rows.forEach { row -> val value=Wire.json.decodeFromJsonElement<HukoriHttpOutput>(row.value);if(value.field==HukoriHttpOutputField.JSON_POINTER)HukoriNetworkActions.pointerTokens(value.pointer) }
        }
        if(type(node,address)==Type.FIELD)require(rows.map{it.value.text("key")}.distinct().size==rows.size) { "字段变量名称重复" }
    }
}
