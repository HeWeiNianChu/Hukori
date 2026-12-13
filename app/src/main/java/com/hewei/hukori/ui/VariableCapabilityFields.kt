package com.hewei.hukori.ui

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.preference.*

private val legacyVariableWrites = listOf("Auto","AppendToLast","AppendToFirst","Override","DeleteValue","DeleteLast","DeleteFirst","Clear","Reverse","Shuffle","Plus1","Minus1","Invert","PlusDelta","MinusDelta","RemoveAtIndex")

@Composable internal fun VariableCapabilityFields(vm:HukoriViewModel,rule:RuleDefinition,provider:String,fields:List<ParameterField>,rawValues:Map<String,JsonElement>,description:String?=null,change:(Map<String,JsonElement>)->Unit) {
    val values=InputReferences.normalize(provider,rawValues)
    val command=provider.startsWith("variable.command.") || provider.startsWith("dictionary.command.")
    val dictionary=provider.startsWith("dictionary.")
    val ephemeral=provider.startsWith("variable.local.")
    val seeds=if(ephemeral)rule.locals else if(command)rule.parameters.mapValues{VariableValue(it.value)}+rule.commandParameters else emptyMap()
    val persisted=LocalReferenceEditor.current?.persisted != false
    var definitions by remember(rule.id,provider){mutableStateOf(seeds)}
    LaunchedEffect(rule.id,provider,seeds){
        definitions=seeds
        if(!ephemeral && (!command || persisted))runCatching{vm.inputVariables.load(if(command)rule.id else "",vm.repo.generation.value)}
            .onSuccess{definitions=it+seeds}
    }
    val effective=fields.associate{it.key to it.defaultValue}+values
    val name=(effective["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val kind=definitions[name]?.let(VariableKind::of)
    val operation=provider.substringAfterLast('.')
    val legacy=(values["legacy"] as? JsonPrimitive)?.booleanOrNull==true
    val scope=if(ephemeral)"本次执行的局部变量" else if(command)"当前指令参数" else "全局变量"
    if(operation=="names")HintText((if(ephemeral)"局部变量仅在本次执行内可用。\n" else "")+"获取$scope 的全部名称，无需额外参数。", continuation = description)
    else {
        if(ephemeral)HintText("局部变量仅在本次执行内可用。")
        var selecting by remember { mutableStateOf(false) }
        val selectionAction = rememberPopupAction(selecting)
        val currentSelectionAction by rememberUpdatedState(selectionAction)
        val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
        var selectionAlive by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { selectionAlive = false } }
        val names=definitions.filterValues{!dictionary || it.type==VariableType.DICTIONARY}.keys.sorted()
        com.hewei.hukori.ui.design.HukoriTextField(name, {change(values+("name" to JsonPrimitive(it)))},
            modifier=androidx.compose.ui.Modifier.fillMaxWidth().padding(bottom=if(LocalFormLayoutOwnsSpacing.current)0.dp else 6.dp)
                .formContent(FormContentKind.FIELD).semantics { this[FormGeometryKey]="field" }, label="名称",
            trailingIcon=if(operation=="create")null else ({
                top.yukonga.miuix.kmp.basic.IconButton(onClick={selecting=true}, modifier=androidx.compose.ui.Modifier.padding(end=8.dp).size(48.dp)) {
                    top.yukonga.miuix.kmp.basic.Icon(controlIcon("material:List"),"选择$scope")
                }
            }))
        FormDialog(scrollHeader=true, show=selecting,title="选择$scope",onDismissRequest={selecting=false}) {
            FormDialogBody(actions={top.yukonga.miuix.kmp.basic.TextButton("取消",{selecting=false},Modifier.fillMaxWidth())}) {
                if(names.isEmpty()) HintText("暂无已保存的名称，可以直接填写名称。")
                Column {
                    names.forEach { candidate -> top.yukonga.miuix.kmp.basic.BasicComponent(title=candidate,modifier=Modifier.formPreferenceInteraction(),onClick={if(selecting && active && selectionAlive && currentSelectionAction === selectionAction)selectionAction.execute {change(values+("name" to JsonPrimitive(candidate)));selecting=false}}) }
                }
            }
        }
    }
    val stateOps=listOf("IsExists","IsNotExists","NotSet","HasBeenSet")
    val allowed=if(legacy && operation=="update")legacyVariableWrites else if(legacy && operation=="compare")VariableOperations.comparisons.take(13)
    else if(operation=="compare")when(kind) {
        VariableKind.OBJECT->stateOps+listOf("EqualTo","NotEqualTo","SameInstance")
        VariableKind.INT->stateOps+listOf("GreaterThan","GreaterThanOrEQ","LessThan","LessThanOrEQ","EqualTo","NotEqualTo")
        VariableKind.BOOLEAN->stateOps+listOf("EqualTo","NotEqualTo")
        null->VariableOperations.comparisons
        else->stateOps+listOf("EqualTo","NotEqualTo","Contains","DoesNotContain","IsEmpty","IsNotEmpty")
    }else if(operation=="update")when(kind) {
        VariableKind.OBJECT->listOf("Clear")
        VariableKind.DICTIONARY->listOf("Set","Clear")
        VariableKind.INT->listOf("Set","Clear","Plus1","Minus1","PlusDelta","MinusDelta")
        VariableKind.BOOLEAN->listOf("Set","Clear","Invert")
        VariableKind.BOOLEAN_LIST->VariableOperations.writes.filterNot{it.startsWith("Plus")||it.startsWith("Minus")}
        VariableKind.STRING_LIST,VariableKind.INT_LIST->VariableOperations.writes.filterNot{it.startsWith("Plus")||it.startsWith("Minus")||it=="Invert"}
        VariableKind.STRING->listOf("Set","Clear","AppendToLast","AppendToFirst","DeleteValue")
        null->VariableOperations.writes
    }else emptyList()
    val selected=if(legacy && operation=="update")legacyVariableWrites.getOrNull((values["legacyOp"] as? JsonPrimitive)?.intOrNull ?: -1)
        else (effective["operation"] as? JsonPrimitive)?.content
    val noValue=selected in (stateOps+listOf("IsEmpty","IsNotEmpty","Clear","Reverse","Shuffle","Plus1","Minus1","Invert","DeleteLast","DeleteFirst")) ||
        !dictionary && operation=="create" && (effective["hasValue"] as? JsonPrimitive)?.booleanOrNull!=true
    val displayed=values.toMutableMap().apply {
        if(selected!=null)put("operation",JsonPrimitive(selected))
        if(values["value"] is JsonArray)put("value",JsonPrimitive(values.getValue("value").toString()))
    }
    val configured=fields.filterNot { it.key in setOf("name","value","source") }.map { field ->
        when {
            field.key=="operation" && allowed.isNotEmpty()->field.copy(choices=allowed)
            legacy && field.key=="type"->field.copy(choices=field.choices.filterNot{it=="Object" || it=="Dictionary"})
            else->field
        }
    }
    val apply: (Map<String,JsonElement>) -> Unit = { updated ->
        // Keep imported ShortX fields and original JSON types unless the user changes that field.
        var next=values+updated.filter{(key,value)->displayed[key]!=value}
        if(legacy && operation=="update" && updated["operation"]!=displayed["operation"]) {
            val index=legacyVariableWrites.indexOf((updated["operation"] as? JsonPrimitive)?.content)
            next=next+("legacyOp" to JsonPrimitive(index))
        }
        if(legacy && operation=="create" && updated["value"]!=displayed["value"] && VariableKind.parse((next["type"] as? JsonPrimitive)?.contentOrNull ?: "String").list) {
            val text=(updated["value"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            runCatching{Wire.json.parseToJsonElement(text)}.getOrNull()?.takeIf{it is JsonArray}?.let{next=next+("value" to it)}
        }
        change(next)
    }
    ParameterInputs(configured,displayed,change=apply)
    HukoriReveal(!noValue, scene = HukoriDisclosureScene.DependentField, modifier = androidx.compose.ui.Modifier.testTag("variable_value_reveal")) {
        fields.find { it.key=="value" }?.let { ParameterInputs(listOf(it),displayed,change=apply) }
    }
    if(legacy && operation=="update")FormSwitchPreference(title="不存在时创建",checked=(values["autoCreate"] as? JsonPrimitive)?.booleanOrNull==true,onCheckedChange={change(values+("autoCreate" to JsonPrimitive(it)))})
    HukoriReveal(selected!=null && allowed.isNotEmpty() && selected !in allowed, scene = HukoriDisclosureScene.ValidationMessage){HintText("所选类型不支持 $selected，请更换操作",true)}
    InlineHelpText(kind==VariableKind.OBJECT && operation in listOf("set","compare"), "对象内容须引用上下文中的真实实例；清空只移除内容，删除还会移除名称。")
}
