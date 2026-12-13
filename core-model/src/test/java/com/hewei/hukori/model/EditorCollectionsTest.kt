package com.hewei.hukori.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class EditorCollectionsTest {
    private fun dialog(spec:DialogSpec)=ScriptNode(provider=DialogCapabilities.provider(spec.kind),configuration=DialogCapabilities.config(spec))
    @Test fun oldDocumentsReceiveEmptyEditorMetadataWithoutChangingValues() {
        val node=Wire.json.decodeFromString<ScriptNode>("""{"id":"old","source":"return 3"}""")
        assertEquals(EditorMetadata(),node.editor)
        val field=Wire.json.decodeFromString<DialogField>("""{"key":"answer","label":"输入"}""")
        assertEquals("answer",field.key);assertEquals("输入",field.label);assertEquals("",field.editor.name)
        assertEquals(node,Wire.json.decodeFromString<ScriptNode>(Wire.json.encodeToString(node)))
    }
    @Test fun renameNeverChangesBusinessKeysLabelsValuesOrOutputs() {
        val source=dialog(DialogSpec(kind=DialogKind.INPUT,fields=listOf(DialogField(key="answer",label="运行时标签",initial=JsonPrimitive(42)))))
        val entry=EditorCollections.entries(source,"fields").single()
        val renamed=EditorCollections.update(source,"fields",entry.id,EditorCollections.named(entry,"用于登录"))
        val field=DialogCapabilities.parse(renamed).fields.single()
        assertEquals("answer",field.key);assertEquals("运行时标签",field.label);assertEquals(JsonPrimitive(42),field.initial)
        assertEquals("用于登录",field.editor.name);assertEquals(source.outputKey,renamed.outputKey)
    }
    @Test fun stableAddressSurvivesReorderAndRejectsRemovedItem() {
        val fields=listOf(DialogField("one",editorId="a",options=listOf(DialogItem("x",title="A",editorId="option-a"))),DialogField("two",editorId="b",options=listOf(DialogItem("y",title="B",editorId="option-b"))))
        val original=dialog(DialogSpec(kind=DialogKind.INPUT,fields=fields))
        val reversed=EditorCollections.set(original,"fields",EditorCollections.entries(original,"fields").reversed().map{it.value})
        assertEquals("option-a",EditorCollections.entries(reversed,"fields/a/options").single().id)
        val removed=EditorCollections.set(reversed,"fields",EditorCollections.entries(reversed,"fields").filterNot{it.id=="a"}.map{it.value})
        assertThrows(IllegalStateException::class.java){EditorCollections.entries(removed,"fields/a/options")}
        assertThrows(IllegalStateException::class.java){EditorCollections.entries(reversed,"fields/0/options")}
    }
    @Test fun duplicateHasNewIdentitiesAndCopiesNestedGroupNames() {
        val source=dialog(DialogSpec(kind=DialogKind.INPUT,fields=listOf(DialogField("answer",editorId="f",editor=EditorMetadata(name="登录输入"),options=listOf(DialogItem("a",title="A",editorId="option-a"))))))
            .copy(editor=EditorMetadata(collections=mapOf("fields/f/options" to "登录选项")))
        val copied=EditorCollections.copyEntry(source,"fields","f")
        val values=DialogCapabilities.parse(copied).fields
        assertEquals(2,values.size);assertNotEquals(values[0].editorId,values[1].editorId);assertNotEquals(values[0].key,values[1].key)
        assertNotEquals(values[0].options[0].editorId,values[1].options[0].editorId)
        assertEquals("登录输入 副本",values[1].editor.name)
        assertEquals("登录选项",copied.editor.collections["fields/${values[1].editorId}/options"])
        assertEquals("登录选项",copied.editor.collections["fields/f/options"])
        val deleted=EditorCollections.set(copied,"fields",EditorCollections.entries(copied,"fields").drop(1).map{it.value})
        assertFalse(deleted.editor.collections.containsKey("fields/f/options"))
    }
    @Test fun flowGroupsRemainAddressableAfterCopyAndReorder() {
        val condition=FlowCondition(id="g",children=listOf(FlowCondition(id="leaf",node=ScriptNode(id="n",source="true"))))
        val source=FlowCapabilities.withSpec(ScriptNode(provider=FlowCapabilities.IF),FlowSpec(branches=listOf(FlowBranch(id="branch",name="有通知",condition=condition))))
        val copied=EditorCollections.copyEntry(source,"branches","branch")
        val branches=FlowCapabilities.parse(copied).branches
        assertEquals(2,branches.size);assertNotEquals(branches[0].condition.id,branches[1].condition.id)
        assertNotEquals(branches[0].condition.children[0].node!!.id,branches[1].condition.children[0].node!!.id)
        assertEquals("leaf",EditorCollections.entries(copied,"branches/branch/condition/children").single().id)
    }
    @Test fun allCollectionTypesCanCreateRenameCopyReorderAndDelete() {
        val sources=listOf(
            dialog(DialogSpec(kind=DialogKind.INPUT)) to "fields",
            dialog(DialogSpec(kind=DialogKind.MENU)) to "items",
            dialog(DialogSpec(kind=DialogKind.ALERT,buttons=emptyList())) to "buttons",
            dialog(DialogSpec(buttons=listOf(DialogButton(editorId="b")))) to "buttons/b/actions",
            NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec()) to "messages",
            NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec()) to "buttons",
            NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec()) to "bodyActions",
            FlowCapabilities.withSpec(ScriptNode(provider=FlowCapabilities.IF),FlowSpec(branches=listOf(FlowBranch(id="b")))) to "branches/b/condition/children",
            FlowCapabilities.withSpec(ScriptNode(provider=FlowCapabilities.IF),FlowSpec(branches=listOf(FlowBranch(id="b")))) to "branches/b/block/actions",
        )
        for((source,path) in sources) {
            val type=EditorCollections.type(source,path)
            val added=EditorCollections.set(source,path,listOf(EditorCollections.newEntry(type,emptyList())))
            val row=EditorCollections.entries(added,path).single()
            val named=EditorCollections.update(added,path,row.id,EditorCollections.named(row,"自定义"))
            val copied=EditorCollections.copyEntry(named,path,row.id)
            assertEquals(path,2,EditorCollections.entries(copied,path).size)
            val ordered=EditorCollections.set(copied,path,EditorCollections.entries(copied,path).reversed().map{it.value})
            assertEquals("自定义 副本",EditorCollections.entries(ordered,path).first().name)
            EditorCollections.validateDraft(ordered,path)
            assertTrue(EditorCollections.entries(EditorCollections.set(ordered,path,emptyList()),path).isEmpty())
        }
    }
    @Test fun draftValidationDoesNotRequireUnrelatedIncompleteParentFields() {
        val source=NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec(whenMillis=-1))
        EditorCollections.validateDraft(source,"messages")
        assertThrows(IllegalArgumentException::class.java){NotificationSpecs.validate(NotificationSpecs.parse(source))}
    }
    @Test fun duplicateAndUnknownIdentitiesCannotSilentlyOverwriteAnotherRow() {
        val source=dialog(DialogSpec(kind=DialogKind.INPUT,fields=listOf(DialogField(editorId="a"))))
        val row=EditorCollections.entries(source,"fields").single()
        assertThrows(IllegalArgumentException::class.java){EditorCollections.set(source,"fields",listOf(row.value,row.value))}
        assertThrows(IllegalStateException::class.java){EditorCollections.update(source,"fields","missing",row.value)}
    }
    @Test fun notificationLimitsAndOrphanedTimeErrorsFollowTheirOwningList() {
        val source=NotificationSpecs.withSpec(ScriptNode(provider=SystemControls.POST),NotificationSpec(
            messages=listOf(NotificationMessage(id="keep"),NotificationMessage(id="remove")),
            invalidInputs=mapOf("消息时间:keep" to "bad", "消息时间:remove" to "bad2", "when" to "parent")))
        val next=EditorCollections.set(source,"messages",EditorCollections.entries(source,"messages").filter{it.id=="keep"}.map{it.value})
        assertEquals(mapOf("消息时间:keep" to "bad", "when" to "parent"),NotificationSpecs.parse(next).invalidInputs)
        val steps=List(32){EditorCollections.newEntry(EditorCollections.Type.STEP,emptyList())}
        val full=EditorCollections.set(next,"bodyActions",steps)
        EditorCollections.validateDraft(full,"bodyActions")
        assertEquals(32,EditorCollections.limit(full,"bodyActions"))
        assertThrows(IllegalArgumentException::class.java){EditorCollections.set(full,"bodyActions",steps+EditorCollections.newEntry(EditorCollections.Type.STEP,emptyList()))}
    }
    @Test fun copyingAWholeFlowMovesItsNestedCollectionNamesToFreshIdentities() {
        val group=FlowCondition(id="group",children=listOf(FlowCondition(id="child")))
        val original=FlowCapabilities.withSpec(ScriptNode(provider=FlowCapabilities.IF,
            editor=EditorMetadata(collections=mapOf("branches/branch/condition/children/group/children" to "子条件"))),
            FlowSpec(branches=listOf(FlowBranch(id="branch",condition=FlowCondition(children=listOf(group))))))
        val copied=NodeTree.newInstance(original)
        val branch=FlowCapabilities.parse(copied).branches.single()
        val groupId=branch.condition.children.single().id
        assertEquals("子条件",copied.editor.collections["branches/${branch.id}/condition/children/$groupId/children"])
        assertFalse(copied.editor.collections.containsKey("branches/branch/condition/children/group/children"))
    }
    @Test fun parameterAndExpressionCopiesPreserveRuntimeDataWithSeparateEditorIdentity() {
        val parameter=ParameterField("count","次数",defaultValue=JsonPrimitive(3),editorId="parameter",editor=EditorMetadata(name="重试次数"))
        val p=EditorCollections.Entry(parameter.editorId,Wire.json.encodeToJsonElement(parameter).jsonObject,EditorCollections.Type.PARAMETER)
        val copied=Wire.json.decodeFromJsonElement<ParameterField>(EditorCollections.duplicate(p,listOf(p)))
        assertNotEquals(parameter.editorId,copied.editorId);assertNotEquals(parameter.key,copied.key)
        assertEquals(parameter.label,copied.label);assertEquals(parameter.defaultValue,copied.defaultValue)
        val expression=HookExpression(expressionMVEL="1 + 2",contextKey="result",editorId="expression",editor=EditorMetadata(name="结果"))
        val e=EditorCollections.Entry(expression.editorId,Wire.json.encodeToJsonElement(expression).jsonObject,EditorCollections.Type.EXPRESSION)
        val expressionCopy=Wire.json.decodeFromJsonElement<HookExpression>(EditorCollections.duplicate(e,listOf(e)))
        assertNotEquals(expression.editorId,expressionCopy.editorId)
        assertEquals(expression.expressionMVEL,expressionCopy.expressionMVEL);assertEquals(expression.contextKey,expressionCopy.contextKey)
        assertEquals("结果 副本",expressionCopy.editor.name)
    }
    @Test fun conditionGroupAndLeafOperationsOnlyChangeTheirOwnState() {
        val source=FlowCapabilities.withSpec(ScriptNode(provider=FlowCapabilities.IF),FlowSpec(branches=listOf(FlowBranch(id="b",
            condition=FlowCondition(children=listOf(FlowCondition(id="g"),FlowCondition(id="leaf",node=ScriptNode(id="node",enabled=true))))))))
        val rows=EditorCollections.entries(source,"branches/b/condition/children")
        assertNull(rows[0].enabled);assertEquals(false,rows[0].invert)
        val group=Wire.json.decodeFromJsonElement<FlowCondition>(EditorCollections.toggle(rows[0],true))
        assertTrue(group.invert);assertTrue(group.children.isEmpty())
        val leaf=Wire.json.decodeFromJsonElement<FlowCondition>(EditorCollections.toggle(rows[1]))
        assertFalse(leaf.node!!.enabled);assertEquals("node",leaf.node!!.id)
    }

    @Test fun parameterCopyUsesVisibleLabelWithoutChangingItsRuntimeLabel() {
        val field=ParameterField("key","运行时名称",editorId="parameter")
        val entry=EditorCollections.Entry(field.editorId,Wire.json.encodeToJsonElement(field).jsonObject,EditorCollections.Type.PARAMETER)
        val duplicate=Wire.json.decodeFromJsonElement<ParameterField>(EditorCollections.duplicate(entry,listOf(entry)))
        assertEquals("运行时名称 副本",duplicate.editor.name)
        assertEquals(field.label,duplicate.label)
        assertNotEquals(field.key,duplicate.key)
    }

    @Test fun componentCollectionWritesArgumentsAndPreservesItsBinding() {
        val spec=DialogSpec(kind=DialogKind.INPUT,fields=listOf(DialogField("input",editorId="field")))
        val node=ScriptNode(component=CapabilityRef("builtin.action.dialog.input",1,DialogCapabilities.config(spec)),configuration=mapOf("retained" to JsonPrimitive("legacy")))
        val copied=EditorCollections.copyEntry(node,"fields","field")
        assertEquals(node.provider,copied.provider)
        assertEquals(node.configuration,copied.configuration)
        assertEquals(node.component!!.id,copied.component!!.id)
        assertEquals(2,DialogCapabilities.parse(copied).fields.size)
        assertEquals(1,DialogCapabilities.parse(node).fields.size)
    }

    @Test fun everyCollectionCanCopyAnEditorNameAtTheLimit() {
        for (type in EditorCollections.Type.entries) {
            val value = EditorCollections.newEntry(type, emptyList())
            val id = (value["editorId"] ?: value.getValue("id")).jsonPrimitive.content
            val source = EditorCollections.Entry(id, value, type).let {
                it.copy(value = EditorCollections.named(it, "名".repeat(256)))
            }
            val copied = EditorCollections.duplicate(source, listOf(source))
            val copyId = (copied["editorId"] ?: copied.getValue("id")).jsonPrimitive.content
            val copy = EditorCollections.Entry(copyId, copied, type)
            assertNotEquals(type.name, source.id, copyId)
            assertEquals(type.name, "名".repeat(253) + " 副本", copy.name)
            assertEquals(type.name, "名".repeat(256), source.name)
            val repeated = EditorCollections.duplicate(copy, listOf(source, copy))
            assertTrue(type.name, EditorCollections.Entry("", repeated, type).name.length <= 256)
        }
    }

    @Test fun copiedNamesKeepCompleteUnicodeAndDoNotTruncateBusinessLabels() {
        val title = "名".repeat(252) + "\uD83D\uDE00" + "尾尾"
        for (type in EditorCollections.Type.entries) {
            val value = EditorCollections.newEntry(type, emptyList())
            val source = EditorCollections.Entry("source", value, type).let {
                it.copy(value = EditorCollections.named(it, title))
            }
            val copied = EditorCollections.duplicate(source, listOf(source))
            assertEquals(type.name, "名".repeat(252) + " 副本", EditorCollections.Entry("copy", copied, type).name)
            assertEquals(type.name, title, source.name)
        }
        val parameter = ParameterField("value", title.repeat(2), editorId = "parameter")
        val entry = EditorCollections.Entry(parameter.editorId, Wire.json.encodeToJsonElement(parameter).jsonObject, EditorCollections.Type.PARAMETER)
        val copied = Wire.json.decodeFromJsonElement<ParameterField>(EditorCollections.duplicate(entry, listOf(entry)))
        assertEquals("名".repeat(252) + " 副本", copied.editor.name)
        assertEquals(parameter.label, copied.label)
    }

    @Test fun nestingInfoTracksRealDepthAcrossDialogsNotificationsAndFlows() {
        val innerDialog = dialog(DialogSpec(kind = DialogKind.ALERT, title = "二次确认"))
        val middleIf = FlowCapabilities.withSpec(
            ScriptNode(id = "if-mid", provider = FlowCapabilities.IF),
            FlowSpec(branches = listOf(FlowBranch(id = "b1", block = FlowBlock(actions = listOf(innerDialog))))),
        )
        val outerDialog = dialog(
            DialogSpec(
                kind = DialogKind.LIST,
                title = "主列表",
                buttons = listOf(
                    DialogButton(
                        id = "ok",
                        label = "确定",
                        editorId = "btn-ok",
                        actions = listOf(DialogActionStep(node = middleIf, editorId = "step-if")),
                    ),
                ),
            ),
        )
        val rule = RuleDefinition(actions = listOf(outerDialog))

        val outerInfo = NodeTree.nestingInfo(rule, outerDialog.id)
        assertEquals(0, outerInfo.totalDepth)
        assertEquals(1, outerInfo.presentationContainers)
        assertTrue(NodeTree.canAddPresentationChild(rule, outerDialog.id))

        val innerInfo = NodeTree.nestingInfo(rule, innerDialog.id)
        assertEquals(2, innerInfo.totalDepth)
        assertEquals(2, innerInfo.presentationContainers)
        assertFalse(NodeTree.canAddPresentationChild(rule, innerDialog.id))
        assertFalse(NodeTree.canInsertPresentationFragment(rule, innerDialog.id, NodeFragment(CapabilityKind.ACTION, node = dialog(DialogSpec(kind = DialogKind.LIST)))))
        assertTrue(NodeTree.canInsertPresentationFragment(rule, innerDialog.id, NodeFragment(CapabilityKind.ACTION, node = ScriptNode(source = "return 1"))))

        val crumbs = NodeTree.collectionBreadcrumbs(rule, outerDialog.id, "buttons/btn-ok/actions")
        assertEquals(listOf("显示列表对话框", "按钮", "确定", "后续动作"), crumbs)
    }

    @Test fun insertNodeSupportsCollectionAddressesForStepsEventsAndConditions() {
        val listDialog = dialog(DialogSpec(kind = DialogKind.LIST, buttons = listOf(DialogButton(id = "ok", label = "确定", editorId = "btn-ok"))))
        val waitAction = ControlCapabilities.withWait(ScriptNode(id = "wait-1", provider = ControlCapabilities.WAIT), WaitUntilSpec())
        val rule = RuleDefinition(actions = listOf(listDialog, waitAction))

        val withStep = rule.insertNode(
            InsertionTarget(CapabilityKind.ACTION, containerId = listDialog.id, collectionAddress = "buttons/btn-ok/actions"),
            NodeFragment(CapabilityKind.ACTION, node = ScriptNode(source = "return 1")),
        )
        val updatedDialog = NodeTree.find(withStep.actions, listDialog.id)!!
        assertEquals(1, DialogCapabilities.parse(updatedDialog).buttons.single().actions.size)

        val withEvent = withStep.insertNode(
            InsertionTarget(CapabilityKind.TRIGGER, containerId = waitAction.id, collectionAddress = "wakeEvents"),
            NodeFragment(CapabilityKind.TRIGGER, trigger = TriggerInstance(spec = BroadcastTriggers.newSpec())),
        )
        val updatedWait = NodeTree.find(withEvent.actions, waitAction.id)!!
        assertEquals(1, ControlCapabilities.parseWait(updatedWait).wakeEvents.size)

        val withCondition = withEvent.insertNode(
            InsertionTarget(CapabilityKind.CONDITION, containerId = waitAction.id, collectionAddress = "condition/children"),
            NodeFragment(CapabilityKind.CONDITION, node = ScriptNode(source = "true")),
        )
        val finalWait = NodeTree.find(withCondition.actions, waitAction.id)!!
        assertEquals(1, ControlCapabilities.parseWait(finalWait).condition.children.size)
    }

    @Test fun bulkItemsParserAndSummariesProduceReadableMetadata() {
        val parsed = EditorCollections.parseBulkItems("Wi-Fi\n蓝牙=bt\n\n飞行模式 = airplane", 0)
        assertEquals(3, parsed.size)
        val entries = parsed.map { EditorCollections.Entry(it["editorId"]!!.jsonPrimitive.content, it, EditorCollections.Type.ITEM) }
        assertEquals("Wi-Fi、蓝牙、飞行模式", EditorCollections.previewSummary(entries, maxItems = 3))
        assertEquals("Wi-Fi、蓝牙 等", EditorCollections.previewSummary(entries, maxItems = 2))
        assertEquals("值: bt", entries[1].summary)
        assertEquals("", entries[0].summary)
    }

    @Test fun newDialogItemDefaultsToBlankTitleAndNullValue() {
        val raw = EditorCollections.newEntry(EditorCollections.Type.ITEM, emptyList())
        val item = Wire.json.decodeFromJsonElement<DialogItem>(raw)
        assertEquals("", item.title)
        assertEquals(JsonNull, item.value)
    }

    @Test fun placeNodeHonorsAnchorAndRestoreNodePreservesOtherEdits() {
        val a1 = ScriptNode(id = "a1", source = "1")
        val a2 = ScriptNode(id = "a2", source = "2")
        val inserted = ScriptNode(id = "a-mid", source = "mid")
        val base = RuleDefinition(name = "测试", actions = listOf(a1, a2))

        val beforeA2 = base.placeNode(InsertionTarget(CapabilityKind.ACTION, anchorId = "a2", after = false), NodeFragment(CapabilityKind.ACTION, node = inserted))
        assertEquals(listOf("a1", "a-mid", "a2"), beforeA2.actions.map { it.id })

        val afterA1 = base.placeNode(InsertionTarget(CapabilityKind.ACTION, anchorId = "a1", after = true), NodeFragment(CapabilityKind.ACTION, node = inserted))
        assertEquals(listOf("a1", "a-mid", "a2"), afterA1.actions.map { it.id })

        val removedThenEdited = beforeA2.removeNode(CapabilityKind.ACTION, "a-mid").copy(name = "已改名")
        val restored = removedThenEdited.restoreNode(NodeFragment(CapabilityKind.ACTION, node = inserted), 1)
        assertEquals("已改名", restored.name)
        assertEquals(listOf("a1", "a-mid", "a2"), restored.actions.map { it.id })
    }

    @Test fun validateRuleProvidesChineseMessagesAndBuiltinNodesResolveIconsAndSummaries() {
        val blankTitle = assertThrows(IllegalArgumentException::class.java) {
            Wire.validateRule(RuleDefinition(name = ""))
        }
        assertEquals("请填写指令标题", blankTitle.message)

        val toast = NodeFragment(CapabilityKind.ACTION, node = ScriptNode(provider = ToastCapability.SHOW, configuration = mapOf("message" to JsonPrimitive("你好世界"))))
        assertEquals("material:Chat", toast.icon())
        assertEquals("你好世界", toast.configuredSummary())

        val brightness = NodeFragment(CapabilityKind.ACTION, node = ScriptNode(provider = SystemControls.BRIGHTNESS, configuration = mapOf("operation" to JsonPrimitive("SET"), "value" to JsonPrimitive("75"))))
        assertEquals("material:Brightness6", brightness.icon())
        assertEquals("设为 75%", brightness.configuredSummary())

        val condNode = ScriptNode(id = "cond-1", source = "true", enabled = false)
        val condSnap = RuleDefinition(name = "单步测试").singleNodeSnapshot(CapabilityKind.CONDITION, condNode)
        assertEquals(1, condSnap.conditions.size)
        assertTrue(condSnap.conditions.single().enabled)
        assertTrue(condSnap.actions.isEmpty())
    }

}
