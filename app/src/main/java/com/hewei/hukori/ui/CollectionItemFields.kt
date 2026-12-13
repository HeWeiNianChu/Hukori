package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.runtime.*
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable internal fun CollectionItemFields(vm:HukoriViewModel,edit:NodeEditSession,node:ScriptNode,address:String,row:EditorCollections.Entry,change:(JsonObject)->Unit) {
    when(row.type) {
        EditorCollections.Type.INTENT_EXTRA -> {
            val extra=Wire.json.decodeFromJsonElement<IntentExtra>(row.value)
            fun set(value:IntentExtra)=change(Wire.json.encodeToJsonElement(value).jsonObject)
            FormFields { EditorField("Extra 键",extra.key,reference=true,referenceKey="intent.${node.id}.${extra.id}.key") { set(extra.copy(key=it)) } }
            FormPreferences { CapabilityChoice("值类型",extra.type.name,IntentExtraType.entries.map { it.name },{ intentExtraTypeLabel(IntentExtraType.valueOf(it)) }) { set(extra.copy(type=IntentExtraType.valueOf(it))) } }
            FormFields { EditorField("值 / 数组 JSON",extra.value,multiline=true,reference=true,referenceKey="intent.${node.id}.${extra.id}.value") { set(extra.copy(value=it)) } }
            HintText("数组使用 JSON 数组或完整列表引用。数值与 Boolean 会按所选类型校验；引用不会重复展开。")
        }
        EditorCollections.Type.HTTP_REQUEST,EditorCollections.Type.HTTP_FIELD,EditorCollections.Type.HTTP_PART,EditorCollections.Type.HTTP_OUTPUT,EditorCollections.Type.DOWNLOAD_OUTPUT -> NetworkCollectionFields(vm,node,address,row,change)
        EditorCollections.Type.FIELD -> {
            val field=Wire.json.decodeFromJsonElement<DialogField>(row.value)
            fun set(value:DialogField)=change(Wire.json.encodeToJsonElement(value).jsonObject)
            FormFields {
                EditorField("变量名称",field.key){set(field.copy(key=it))}
                EditorField("标签",field.label,reference=true,referenceKey="dialog.${node.id}.field.${field.editorId}.label"){set(field.copy(label=it))}
                EditorField("提示文字",field.hint,reference=true,referenceKey="dialog.${node.id}.field.${field.editorId}.hint"){set(field.copy(hint=it))}
            }
            FormPreferences {
                CapabilityChoice("字段类型",field.kind.name,DialogFieldKind.entries.map{it.name},{DialogFieldKind.valueOf(it).title}){set(field.copy(kind=DialogFieldKind.valueOf(it),initial=JsonNull))}
                FormSwitchPreference(title="必填",checked=field.required,onCheckedChange={set(field.copy(required=it))})
            }
            JsonValueField("默认值",field.initial,"dialog.${node.id}.field.${field.editorId}.initial"){set(field.copy(initial=it))}
            HukoriReveal(field.kind in setOf(DialogFieldKind.SINGLE,DialogFieldKind.MULTIPLE), scene = HukoriDisclosureScene.DependentField) {
                NodeCollectionLink(vm,node.id,"$address/${field.editorId}/options","选项",field.options.size)
            }
            HukoriReveal(field.kind in setOf(DialogFieldKind.INTEGER,DialogFieldKind.DECIMAL), scene = HukoriDisclosureScene.FormSection) { FormFields {
                OptionalNumberField("最小值",field.minimum){set(field.copy(minimum=it))}
                OptionalNumberField("最大值",field.maximum){set(field.copy(maximum=it))}
            } }
            HukoriReveal(field.kind in setOf(DialogFieldKind.TEXT,DialogFieldKind.MULTILINE,DialogFieldKind.PASSWORD,DialogFieldKind.EMAIL,DialogFieldKind.PHONE), scene = HukoriDisclosureScene.DependentField) {
                NumberSetting("最大长度",field.maxLength.toFloat(),1f..131072f){set(field.copy(maxLength=it.toInt()))}
            }
        }
        EditorCollections.Type.BUTTON -> {
            val b=Wire.json.decodeFromJsonElement<DialogButton>(row.value)
            fun set(value:DialogButton)=change(Wire.json.encodeToJsonElement(value).jsonObject)
            FormFields {
                EditorField("按钮文字",b.label,reference=true,referenceKey="dialog.${node.id}.button.${b.editorId}.label"){set(b.copy(label=it))}
            }
            FormPreferences { FormSwitchPreference(title="此按钮提交结果",checked=b.submit,onCheckedChange={set(b.copy(submit=it))}) }
            if(DialogCapabilities.parse(node).kind==DialogKind.ALERT)JsonValueField("按钮返回值",b.value,"dialog.${node.id}.button.${b.editorId}.value"){set(b.copy(value=it))}
            NodeCollectionLink(vm,node.id,"$address/${b.editorId}/actions","点击后的步骤",b.actions.size)
            FormSection("高级设置", initial = false) {
                FormFields {
                    EditorField("按钮标识（用于结果 buttonId）",b.id){set(b.copy(id=it))}
                }
            }
        }
        EditorCollections.Type.ITEM -> {
            val item=Wire.json.decodeFromJsonElement<DialogItem>(row.value)
            fun set(value:DialogItem)=change(Wire.json.encodeToJsonElement(value).jsonObject)
            val isMenu = address=="items" && DialogCapabilities.parse(node).kind==DialogKind.MENU
            val hasAdvanced = remember(item.editorId) {
                item.icon.isNotBlank() || item.selected || !item.enabled ||
                    (item.value != JsonNull && (item.value as? JsonPrimitive)?.contentOrNull != item.title)
            }
            FormFields {
                EditorField("名称",item.title,reference=true,referenceKey="dialog.item.${item.editorId}.title"){ nextTitle ->
                    val synced = if (item.value == JsonNull || (item.value as? JsonPrimitive)?.contentOrNull == item.title) {
                        if (nextTitle.isEmpty()) JsonNull else JsonPrimitive(nextTitle)
                    } else item.value
                    set(item.copy(title=nextTitle, value=synced))
                }
                EditorField("描述（可选）",item.description,multiline=true,reference=true,referenceKey="dialog.item.${item.editorId}.description"){set(item.copy(description=it))}
            }
            if(isMenu) {
                NodeCollectionLink(vm,node.id,"$address/${item.editorId}/actions","点击后的步骤",item.actions.size)
            }
            FormSection("更多设置", initial = hasAdvanced) {
                FormBlocks {
                    JsonValueField("返回值",item.value,"dialog.item.${item.editorId}.value"){set(item.copy(value=it))}
                    FormFields {
                        EditorField("图标（名称或 app://包名）",item.icon){set(item.copy(icon=it))}
                    }
                    FormPreferences {
                        if (!isMenu) FormSwitchPreference(title="默认选中",checked=item.selected,onCheckedChange={set(item.copy(selected=it))})
                        FormSwitchPreference(title="可选择",checked=item.enabled,onCheckedChange={set(item.copy(enabled=it))})
                    }
                }
            }
        }
        EditorCollections.Type.STEP -> DialogStepEditor(vm,Wire.json.decodeFromJsonElement(row.value),NotificationSpecs.providerOf(node) in NotificationSpecs.publishers){change(Wire.json.encodeToJsonElement(it).jsonObject)}
        EditorCollections.Type.MESSAGE -> {
            val message=Wire.json.decodeFromJsonElement<NotificationMessage>(row.value)
            val spec=NotificationSpecs.parse(node)
            fun set(value:NotificationMessage)=change(Wire.json.encodeToJsonElement(value).jsonObject)
            FormFields {
                EditorField("发送者",message.sender,reference=true){set(message.copy(sender=it))}
                EditorField("消息内容",message.text,multiline=true,reference=true){set(message.copy(text=it))}
                EditorField("发送时间（Unix 毫秒）",spec.invalidInputs["消息时间:${message.id}"] ?: message.timestamp.toString()){raw->
                    val time=raw.toLongOrNull()?.takeIf{it>=0}
                    val next=spec.copy(messages=spec.messages.map{if(it.id==message.id && time!=null)it.copy(timestamp=time)else it},
                        invalidInputs=if(time==null)spec.invalidInputs+("消息时间:${message.id}" to raw)else spec.invalidInputs-"消息时间:${message.id}")
                    edit.update(edit.value.copy(node=NotificationSpecs.withSpec(requireNotNull(edit.value.node),next)))
                }
                EditorField("头像（应用图标或图片 URI）",message.avatar,reference=true){set(message.copy(avatar=it))}
            }
            FormPreferences{FormSwitchPreference(title="自己发出的消息",checked=message.outgoing,onCheckedChange={set(message.copy(outgoing=it))})}
        }
        EditorCollections.Type.NOTIFICATION_BUTTON -> {
            val button=Wire.json.decodeFromJsonElement<NotificationButton>(row.value)
            fun set(value:NotificationButton)=change(Wire.json.encodeToJsonElement(value).jsonObject)
            EditorField("按钮文字",button.label,reference=true){set(button.copy(label=it))}
            NotificationIconField(vm,node.id,"button:${button.id}","按钮图标",button.icon){set(button.copy(icon=it))}
            FormPreferences { FormSwitchPreference(title="直接回复",checked=button.reply,onCheckedChange={set(button.copy(reply=it))}) }
            HukoriReveal(button.reply, scene = HukoriDisclosureScene.FormSection) { FormBlocks {
                EditorField("回复输入提示",button.replyLabel){set(button.copy(replyLabel=it))}
                HintText("后续动作可通过 {notificationReply} 读取回复文本；输入内容不会自动发送给其他应用。")
            } }
            NodeCollectionLink(vm,node.id,"$address/${button.id}/actions","点击后的步骤",button.actions.size)
        }
        EditorCollections.Type.BRANCH -> FlowBranchFields(vm,edit,node,row.id)
        EditorCollections.Type.CONDITION -> {
            val group=Wire.json.decodeFromJsonElement<FlowCondition>(row.value)
            if(group.node==null) {
                FormPreferences {
                    CapabilityChoice("组合方式",group.mode.name,ConditionMode.entries.map{it.name},{if(it=="ALL")"全部满足" else "任一满足"}){change(Wire.json.encodeToJsonElement(group.copy(mode=ConditionMode.valueOf(it))).jsonObject)}
                    FormSwitchPreference(title="组合取反",checked=group.invert,onCheckedChange={change(Wire.json.encodeToJsonElement(group.copy(invert=it)).jsonObject)})
                }
                NodeCollectionLink(vm,node.id,"$address/${group.id}/children","条件",group.children.size)
            } else EmbeddedNodeFields(vm,requireNotNull(group.node),CapabilityKind.CONDITION){change(Wire.json.encodeToJsonElement(group.copy(node=it)).jsonObject)}
        }
        EditorCollections.Type.ACTION -> EmbeddedNodeFields(vm,Wire.json.decodeFromJsonElement(row.value),CapabilityKind.ACTION){change(Wire.json.encodeToJsonElement(it).jsonObject)}
        EditorCollections.Type.KEY_MEMBER -> {
            val member = Wire.json.decodeFromJsonElement<KeyMember>(row.value)
            KeyButtonField(member.button, keyboardOnly = true) { button -> change(Wire.json.encodeToJsonElement(member.copy(button = button)).jsonObject) }
        }
        EditorCollections.Type.EVENT -> {
            val event=Wire.json.decodeFromJsonElement<TriggerInstance>(row.value)
            val definitions=BuiltinCapabilities.definitions.filter { it.kind==CapabilityKind.TRIGGER }
            val selected=event.component?.id ?: definitions.firstOrNull { it.trigger?.provider==event.spec.provider }?.id.orEmpty()
            val open=LocalNodeNavigate.current;val key=LocalNodeEditKey.current
            FormPreferences {
                CapabilityChoice("事件类型",selected,definitions.map{it.id},{id->definitions.firstOrNull{it.id==id}?.name ?: id}) { id ->
                    val definition=definitions.first{it.id==id}
                    change(Wire.json.encodeToJsonElement(event.copy(spec=requireNotNull(definition.trigger),component=null)).jsonObject)
                }
            }
            CollectionLink("配置事件",1,nodeTitle(NodeFragment(CapabilityKind.TRIGGER,trigger=event),vm)) {
                open(Route.CapabilityInstance(key,event.id,CapabilityKind.TRIGGER))
            }
        }
        EditorCollections.Type.PARAMETER,EditorCollections.Type.EXPRESSION,EditorCollections.Type.KEY_STEP -> Unit
    }
}

@Composable private fun EmbeddedNodeFields(vm:HukoriViewModel,node:ScriptNode,kind:CapabilityKind,change:(ScriptNode)->Unit) {
    // Reuse the normal capability editor for behavior/configuration; its child draft stays private.
    val open=LocalNodeNavigate.current;val key=LocalNodeEditKey.current
    val definitions=BuiltinCapabilities.definitions.filter{it.kind==kind}
    val selected=node.component?.id ?: definitions.firstOrNull{it.script?.provider==node.provider && (node.provider.isNotBlank() || it.script?.language==node.language)}?.id.orEmpty()
    FormPreferences {
        CapabilityChoice("类型",selected,definitions.map{it.id},{id->definitions.firstOrNull{it.id==id}?.name ?: id}){id->
            val body=FlowEditorLists.newEditorScript(definitions.first{it.id==id})
            change(body.copy(id=node.id,editor=node.editor))
        }
    }
    CollectionLink("配置${if(kind==CapabilityKind.CONDITION)"条件" else "动作"}",1,nodeTitle(NodeFragment(kind,node=node),vm)) { open(Route.CapabilityInstance(key,node.id,kind)) }
}
