package com.hewei.hukori.ui

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class NodePresentationTest {
    @Test fun clipboardCatalogUsesComplexPagesAndCompactActionSheets() {
        assertEquals(13, GlobalClipboardCapabilities.definitions.size)
        assertEquals(setOf(GlobalClipboardCapabilities.ADD, GlobalClipboardCapabilities.READ,
            GlobalClipboardCapabilities.EDIT, GlobalClipboardCapabilities.DELETE, GlobalClipboardCapabilities.ITEM_MATCH,
            GlobalClipboardCapabilities.CONTAINS, GlobalClipboardCapabilities.SOURCE_MATCH), GlobalClipboardCapabilities.pages)
        GlobalClipboardCapabilities.definitions.forEach { definition ->
            val expected = if (definition.script!!.provider in GlobalClipboardCapabilities.pages)
                NodePresentation.PAGE else NodePresentation.SHEET
            assertEquals(expected, nodePresentation(NodeFragment(definition.kind, node = definition.script), null))
            assertEquals(expected, nodePresentation(NodeFragment(definition.kind,
                node = ScriptNode(component = CapabilityRef(definition.id, definition.version))), definition))
        }
    }

    @Test fun pinnedFlowAndScriptReferencesExposeNativeEditorsWithoutLosingInstanceOptions() {
        val definitions = FlowCapabilities.definitions + BuiltinCapabilities.definitions.filter {
            it.id in listOf(CapabilityKind.ACTION, CapabilityKind.CONDITION).flatMap { kind ->
                Language.entries.map { "builtin.${kind.name.lowercase()}.${it.name.lowercase()}" }
            }
        }
        assertEquals(9, definitions.size)
        for (definition in definitions) {
            val original = ScriptNode(id = "instance-${definition.id}", enabled = false, invert = true,
                timeoutMs = 650, thread = ScriptThread.IO, singleShot = true,
                outputKey = "ownedResult", continueOnError = true, root = true,
                note = "preserved note", editor = EditorMetadata(name = "preserved name"),
                source = "dormant reference source", provider = "dormant.provider",
                component = CapabilityRef(definition.id, definition.version))
            val fragment = NodeFragment(definition.kind, node = original)
            val view = requireNotNull(com.hewei.hukori.data.builtinNativeEditorFragment(fragment))
            val native = requireNotNull(view.node)
            assertEquals(if (definition.script!!.provider.isEmpty()) NodePresentation.CODE else NodePresentation.PAGE,
                nodePresentation(fragment, definition))
            assertNotNull(original.component)
            assertNull(native.component)
            assertEquals(original, native.copy(language = original.language, source = original.source,
                provider = original.provider, configuration = original.configuration,
                boundParameters = original.boundParameters, component = original.component))
            assertEquals(definition.script!!.language, native.language)
            assertEquals(definition.script!!.source, native.source)
            if (native.provider in FlowCapabilities.providers) {
                val spec = FlowCapabilities.parse(native)
                assertEquals(1, spec.branches.size)
                if (native.provider == FlowCapabilities.APPLICATION_SET) {
                    assertEquals(FlowMode.APPLICATION_SET, spec.mode)
                    assertEquals(ApplicationSetCapabilities.ALL, spec.applicationSetId)
                } else {
                    val condition = FlowCapabilities.conditions(spec.branches.single().condition).single()
                    assertEquals(Language.MVEL, condition.language)
                    assertEquals("false", condition.source)
                    val second = requireNotNull(com.hewei.hukori.data.builtinNativeEditorFragment(
                        fragment.copy(node = original.copy(id = "second-instance")))).node!!
                    assertNotEquals(condition.id, FlowCapabilities.conditions(
                        FlowCapabilities.parse(second).branches.single().condition).single().id)
                }
            }
            assertEquals(view, com.hewei.hukori.data.builtinNativeEditorFragment(fragment))
            assertNull(com.hewei.hukori.data.builtinNativeEditorFragment(fragment.copy(node = original.copy(
                component = CapabilityRef(definition.id, definition.version + 1)))))
            assertNull(com.hewei.hukori.data.builtinNativeEditorFragment(fragment.copy(node = original.copy(
                component = CapabilityRef("custom.${definition.id}", definition.version)))))
            assertNull(com.hewei.hukori.data.builtinNativeEditorFragment(fragment.copy(node = original.copy(
                component = CapabilityRef(definition.id, definition.version, mapOf("unexpected" to JsonPrimitive("value")))))))
        }
    }

    @Test fun keyChordAndAppInformationRespectNativeAndBuiltinDraftBoundaries() {
        (listOf(KeyChordAction.definition to NodePresentation.PAGE, AppInfoAction.definition to NodePresentation.PAGE) +
            ScreenToolActions.definitions.map { it to NodePresentation.PAGE }).forEach { (definition, expected) ->
            assertEquals(expected, nodePresentation(NodeFragment(CapabilityKind.ACTION, node = definition.script), null))
            assertEquals(expected, nodePresentation(NodeFragment(CapabilityKind.ACTION, node = ScriptNode(component = CapabilityRef(definition.id, 1))), definition))
        }
    }

    @Test fun pinnedApplicationTriggersKeepTheirNativePresentationAndDraftIdentity() {
        ApplicationTriggers.definitions.forEach { definition ->
            val reference = NodeFragment(CapabilityKind.TRIGGER, trigger = TriggerInstance(
                id = "owned-reference", enabled = false, component = CapabilityRef(definition.id, definition.version)))
            val native = reference.copy(trigger = reference.trigger!!.copy(spec = definition.trigger!!, component = null))
            assertEquals(definition.id, nodePresentation(native, null), nodePresentation(reference, definition))
            assertEquals(definition.trigger, builtinApplicationTriggerTemplate(reference, definition))
            assertEquals("owned-reference", reference.trigger!!.id)
            assertFalse(reference.trigger!!.enabled)
            assertNotNull(reference.component)
            val custom = definition.copy(id = "owned-custom")
            assertNull(builtinApplicationTriggerTemplate(reference.copy(trigger = reference.trigger!!.copy(
                component = CapabilityRef(custom.id, custom.version))), custom))
            assertNull(builtinApplicationTriggerTemplate(reference, definition.copy(version = definition.version + 1)))
        }
    }

    @Test fun variableNfcShortcutsAndTriggerTagsUseSharedSimpleEditors() {
        val definitions=listOf(VariableTriggers.definition,NfcTriggers.definition,TriggerTags.definition)+ShortcutCapabilities.definitions
        for(definition in definitions) {
            val native=if(definition.kind==CapabilityKind.TRIGGER)NodeFragment(definition.kind,trigger=TriggerInstance(spec=requireNotNull(definition.trigger)))
                else NodeFragment(definition.kind,node=requireNotNull(definition.script))
            assertEquals(definition.name,NodePresentation.SHEET,nodePresentation(native,definition))
            val ref=CapabilityRef(definition.id,definition.version)
            val component=if(definition.kind==CapabilityKind.TRIGGER)NodeFragment(definition.kind,trigger=TriggerInstance(component=ref))
                else NodeFragment(definition.kind,node=ScriptNode(component=ref))
            assertEquals(definition.name,NodePresentation.SHEET,nodePresentation(component,definition))
            if(definition.kind==CapabilityKind.TRIGGER) {
                assertEquals(definition.name,requireNotNull(definition.trigger).title())
                assertEquals(native.preview,requireNotNull(definition.trigger).summary())
            }
        }
    }

    @Test fun fileMediaTextFormsExposeAllSupportedFilters() {
        val expected = mapOf(
            FileMediaTriggers.FILE_CHANGED to listOf("path", "fileName"),
            FileMediaTriggers.FILE_WRITTEN to listOf("path", "fileName"),
            FileMediaTriggers.MEDIA_ADDED to listOf("uri", "path", "fileName", "volume", "packageName"),
            FileMediaTriggers.MEDIA_DELETED to listOf("uri", "path", "fileName", "volume", "packageName"),
            FileMediaTriggers.DOWNLOAD to listOf("packageName", "fileName", "uri"),
            FileMediaTriggers.SCREEN_RECORD to emptyList(),
        )
        assertEquals(FileMediaTriggers.ids, expected.keys)
        expected.forEach { (provider, keys) ->
            assertEquals(provider, keys, triggerMatchTextFields(provider).map { it.key })
        }
        assertEquals("媒体所有者包名", triggerMatchTextFields(FileMediaTriggers.MEDIA_ADDED).last().label)
        assertEquals("媒体所有者包名", triggerMatchTextFields(FileMediaTriggers.MEDIA_DELETED).last().label)
        assertEquals("提交应用包名", triggerMatchTextFields(FileMediaTriggers.DOWNLOAD).first().label)
    }

    @Test fun dedicatedApplicationPickersKeepPackageMatchingWithoutDuplicateTextFields() {
        (ApplicationTriggers.ids + ScreenshotTriggers.ID).forEach { provider ->
            assertTrue(provider, TriggerTextMatching.fields(provider).any { it.key == "packageName" })
            assertFalse(provider, triggerMatchTextFields(provider).any { it.key == "packageName" })
        }
        assertEquals(listOf("title", "text", "notificationId", "tag", "channelId"),
            triggerMatchTextFields(ApplicationTriggers.NOTIFICATION).map { it.key })
    }

    @Test fun controlEditorsDoNotExposeUnsetDefaultsOrModifyTheReference() {
        (ControlCapabilities.definitions + WallpaperAction.definitions).forEach { definition ->
            val original = ScriptNode(id = "owned-reference", enabled = false, note = "keep",
                component = CapabilityRef(definition.id, definition.version))
            val preview = controlEditorNode(original, definition)
            definition.parameters.filter { it.defaultValue == JsonNull }.forEach { field ->
                assertFalse(definition.id + ":" + field.key, preview.boundParameters.containsKey(field.key))
                assertEquals("", ControlCapabilities.text(preview, field.key))
            }
            definition.parameters.filter { it.defaultValue != JsonNull }.forEach { field ->
                assertEquals(field.defaultValue, ControlCapabilities.values(preview)[field.key])
            }
            assertEquals(original.component, preview.component)
            assertEquals(original.id, preview.id)
            assertFalse(preview.enabled)
            assertEquals("keep", preview.note)
            assertTrue(original.boundParameters.isEmpty())
            assertTrue(original.configuration.isEmpty())
        }
    }

    @Test fun controlEditorsPreserveExplicitValuesAndTheirPrecedence() {
        val definition = ControlCapabilities.definitions.single { it.script?.provider == ControlCapabilities.RULE_ENABLED }
        val original = ScriptNode(component = CapabilityRef(definition.id, definition.version,
            mapOf("ruleId" to JsonPrimitive("null"), "state" to JsonPrimitive("OFF"))),
            boundParameters = mapOf("state" to JsonPrimitive("ON")))
        val preview = controlEditorNode(original, definition)
        assertEquals("null", ControlCapabilities.text(preview, "ruleId"))
        assertEquals("OFF", ControlCapabilities.text(preview, "state"))
        assertEquals(original.component, preview.component)
        val explicitNull = original.copy(component = original.component!!.copy(arguments = mapOf("ruleId" to JsonNull)))
        assertEquals(JsonNull, ControlCapabilities.values(controlEditorNode(explicitNull, definition))["ruleId"])
        val wallpaper = WallpaperAction.definitions.single()
        val imageNode = ScriptNode(component = CapabilityRef(wallpaper.id, wallpaper.version,
            mapOf("image" to JsonPrimitive("content://owned/image"), "target" to JsonPrimitive("LOCK"))))
        assertEquals(WallpaperSpec("content://owned/image", WallpaperTarget.LOCK),
            WallpaperAction.parse(controlEditorNode(imageNode, wallpaper)))
    }

    @Test fun controlAndWallpaperFormsUseTheirActualComplexity() {
        (ControlCapabilities.definitions + WallpaperAction.definitions).forEach { definition ->
            val expected = if(definition.script!!.provider in setOf(ControlCapabilities.WAIT, WallpaperAction.PROVIDER)) NodePresentation.PAGE else NodePresentation.SHEET
            assertEquals(definition.id, expected, nodePresentation(NodeFragment(definition.kind, node = definition.script), null))
            assertEquals(definition.id, expected, nodePresentation(NodeFragment(definition.kind,
                node = ScriptNode(component = CapabilityRef(definition.id, definition.version))), definition))
        }
        val fixed=WallpaperAction.definitions.single().copy(id="custom.fixed.wallpaper",parameters=emptyList())
        assertEquals(NodePresentation.SHEET,nodePresentation(NodeFragment(fixed.kind,node=ScriptNode(component=CapabilityRef(fixed.id,fixed.version))),fixed))
        val declared=WallpaperAction.definitions.single().copy(id="custom.wallpaper")
        assertEquals(NodePresentation.SHEET,nodePresentation(NodeFragment(declared.kind,node=ScriptNode(component=CapabilityRef(declared.id,declared.version))),declared))
        val longForm=declared.copy(parameters=declared.parameters+ParameterField("notes","备注",multiline=true))
        assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(longForm.kind,node=ScriptNode(component=CapabilityRef(longForm.id,longForm.version))),longForm))
    }
    @Test fun gestureNodesKeepSimpleSheetsReplayPageAndCustomParameterOwnership() {
        GestureCapabilities.definitions.forEach { definition ->
            val provider = requireNotNull(definition.script).provider
            val expected = if (provider == GestureCapabilities.PLAY) NodePresentation.PAGE else NodePresentation.SHEET
            assertEquals(expected, nodePresentation(NodeFragment(definition.kind, node = definition.script), null))
            assertEquals(expected, nodePresentation(NodeFragment(definition.kind,
                node = ScriptNode(component = CapabilityRef(definition.id, definition.version))), definition))
        }
        val custom = GestureCapabilities.definitions.first().copy(id = "custom.gesture",
            parameters = listOf(ParameterField("custom", "自定义配置", multiline = true)))
        // Persisted component instances may still contain a stale native provider.
        val fragment = NodeFragment(custom.kind, node = ScriptNode(provider = GestureCapabilities.START,
            component = CapabilityRef(custom.id, custom.version)))
        assertFalse(GestureCapabilities.standardFields(custom))
        assertEquals(NodePresentation.PAGE, nodePresentation(fragment, custom))
    }

    @Test fun fileMediaReferenceAndNativeFormsKeepTheSameFieldsOnFirstEdit() {
        FileMediaTriggers.definitions.forEach { definition ->
            val spec = requireNotNull(definition.trigger)
            val reference = TriggerInstance(id = "existing-${definition.id}", enabled = false,
                component = CapabilityRef(definition.id, definition.version))
            val before = NodeFragment(CapabilityKind.TRIGGER, trigger = reference)
            val resolved = requireNotNull(fileMediaEditorSpec(before))
            assertEquals(definition.id, spec, resolved)
            assertEquals(reference, before.trigger) // Reading never materializes the draft.
            val field = triggerMatchTextFields(resolved.provider).firstOrNull()
            val changed = if(field == null) resolved else TriggerTextMatching.withMatch(resolved,
                field.key, TextMatchSpec(patterns = listOf("owned-value")))
            val after = before.copy(trigger = reference.copy(spec = changed, component = null))
            assertEquals(changed, fileMediaEditorSpec(after))
            assertEquals(triggerMatchTextFields(resolved.provider),
                triggerMatchTextFields(requireNotNull(fileMediaEditorSpec(after)).provider))
            assertEquals(reference.id, after.trigger!!.id)
            assertFalse(after.trigger!!.enabled)
            assertNotNull(before.component)
        }
    }

    @Test fun fileMediaEditorDoesNotResolveCustomUnknownOrOtherReferences() {
        val definition = FileMediaTriggers.definitions.first()
        // A reference takes precedence over a stale embedded native spec.
        fun referenced(id: String, version: Int) = NodeFragment(CapabilityKind.TRIGGER,
            trigger = TriggerInstance(spec = requireNotNull(definition.trigger),
                component = CapabilityRef(id, version)))
        assertNull(fileMediaEditorSpec(referenced("custom.file", 1)))
        assertNull(fileMediaEditorSpec(referenced(definition.id, definition.version + 1)))
        val other = BuiltinCapabilities.definitions.first {
            it.kind == CapabilityKind.TRIGGER && it.trigger?.provider !in FileMediaTriggers.ids
        }
        assertNull(fileMediaEditorSpec(referenced(other.id, other.version)))
        assertNull(fileMediaEditorSpec(NodeFragment(CapabilityKind.ACTION, node = ScriptNode())))
        assertNull(fileMediaEditorSpec(NodeFragment(CapabilityKind.TRIGGER,
            trigger = TriggerInstance(spec = requireNotNull(other.trigger)))))
    }

    @Test fun fileMediaFormsUseSharedDraftRouting() {
        FileMediaTriggers.definitions.forEach { d ->
            val expected=if(d.trigger!!.provider==FileMediaTriggers.SCREEN_RECORD)NodePresentation.SHEET else NodePresentation.PAGE
            assertEquals(d.name,expected,nodePresentation(NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=d.trigger!!)),null))
            assertEquals(d.name,expected,nodePresentation(NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(component=CapabilityRef(d.id,d.version))),d))
        }
    }

    @Test fun applicationActionsKeepSimpleDialogsAndBackgroundPageForNativeAndComponents() {
        ApplicationActions.definitions.forEach { definition ->
            val provider = definition.script!!.provider
            val expected = if(provider == ApplicationActions.CLEAR_BACKGROUND) NodePresentation.PAGE else NodePresentation.SHEET
            assertEquals(provider, expected, nodePresentation(NodeFragment(definition.kind, node = definition.script), null))
            assertEquals(provider, expected, nodePresentation(NodeFragment(definition.kind, node = ScriptNode(component = CapabilityRef(definition.id, definition.version))), definition))
        }
    }

    @Test fun touchIdleUsesAShortSheetWithNativeAndBuiltinDrafts() {
        val definition=TouchIdleTriggers.definition
        val spec=requireNotNull(definition.trigger)
        val fragment=NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=spec))
        assertEquals("无操作",spec.title())
        assertEquals("10 分钟 / 全部物理屏幕",spec.summary())
        assertEquals(NodePresentation.SHEET,nodePresentation(fragment,null))
        assertEquals(NodePresentation.SHEET,nodePresentation(NodeFragment(CapabilityKind.TRIGGER,
            trigger=TriggerInstance(component=CapabilityRef(definition.id,definition.version))),definition))
    }

    @Test fun deviceInteractionsUseConfirmedPageAndDialogBoundaries() {
        DeviceInteractions.definitions.forEach { definition ->
            val provider = definition.script!!.provider
            val expected = if(provider in DeviceInteractions.pages) NodePresentation.PAGE else NodePresentation.SHEET
            assertEquals(provider, expected, nodePresentation(NodeFragment(definition.kind, node=definition.script), null))
            assertEquals(provider, expected, nodePresentation(NodeFragment(definition.kind, node=ScriptNode(component=CapabilityRef(definition.id, definition.version))), definition))
        }
    }

    @Test fun externalTriggersKeepTheirNamesSummariesAndPageRouting() {
        ExternalTriggers.definitions.forEach { definition ->
            val spec = requireNotNull(definition.trigger)
            val native = NodeFragment(CapabilityKind.TRIGGER, trigger = TriggerInstance(spec = spec))
            assertEquals(definition.name, spec.title())
            assertEquals(definition.name, native.title)
            assertEquals(ExternalTriggers.summary(spec), native.preview)
            assertEquals(ExternalTriggers.summary(spec), spec.summary())
            assertTrue(spec.summary().isNotBlank())
            assertEquals(NodePresentation.PAGE, nodePresentation(native, null))
            assertEquals(NodePresentation.PAGE, nodePresentation(NodeFragment(CapabilityKind.TRIGGER,
                trigger = TriggerInstance(component = CapabilityRef(definition.id, definition.version))), definition))
        }
    }
    @Test fun networkActionsUsePagesForNativeAndBuiltinComponents() {
        HukoriNetworkActions.builtins.forEach { d ->
            assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(d.kind,node=d.script),null))
            assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(d.kind,node=ScriptNode(component=CapabilityRef(d.id,d.version))),d))
        }
    }
    @Test fun allBuiltinsHaveAnExplicitPresentation() {
        val counts=BuiltinCapabilities.definitions.groupingBy { d ->
            val fragment=if(d.kind==CapabilityKind.TRIGGER) NodeFragment(d.kind,trigger=TriggerInstance(spec=requireNotNull(d.trigger))) else NodeFragment(d.kind,node=requireNotNull(d.script))
            nodePresentation(fragment,null)
        }.eachCount()
        // This task can be built alone or with the registered application-service task.
        // Keep exact expected routes for that independently owned addition without making
        // our task depend back on a task that already depends on this control-flow revision.
        val servicePages = setOf("system.activity.start", "system.service.start")
        val serviceSheets = setOf("system.app.suspend", "system.app.unsuspend", "system.process.kill",
            "system.service.stop", "system.sim.control", "system.audio.focus", "system.process.start",
            "system.service.running.match", "system.app.window.focus.match", "system.memory.available.match",
            "system.activity.visible.match")
        val registered = BuiltinCapabilities.definitions.mapNotNull { it.script?.provider }.toSet()
        val services = (servicePages + serviceSheets).intersect(registered)
        assertTrue("Application-service catalog must be complete when included", services.isEmpty() || services == servicePages + serviceSheets)
        // Application sets add 3 multiline pages + 1 iteration page, and 5 short sheets.
        // KeyTriggers.SINGLE and KeyChordAction were promoted from SHEET to PAGE (+2 PAGE, -2 SHEET).
        assertEquals(mapOf(NodePresentation.CODE to 6,
            NodePresentation.PAGE to 97 + ScreenToolActions.providers.size + ExecutionDomains.definitions.size + HukoriNetworkActions.providers.size + servicePages.intersect(services).size + 4 + 1 + GlobalClipboardCapabilities.pages.size,
            NodePresentation.SHEET to 185 + ApplicationCapabilities.definitions.size + serviceSheets.intersect(services).size + 5 + 13 + GlobalClipboardCapabilities.definitions.size - GlobalClipboardCapabilities.pages.size), counts)
    }
    @Test fun applicationSetFormsMatchActualContentForNativeAndComponentEntries() {
        val pages=setOf(ApplicationSetCapabilities.CREATE,ApplicationSetCapabilities.ADD,ApplicationSetCapabilities.REMOVE)
        assertEquals(8,ApplicationSetCapabilities.definitions.size)
        ApplicationSetCapabilities.definitions.forEach { definition ->
            val expected=if(definition.script!!.provider in pages)NodePresentation.PAGE else NodePresentation.SHEET
            assertEquals(definition.id,expected,nodePresentation(NodeFragment(definition.kind,node=definition.script),null))
            assertEquals(definition.id,expected,nodePresentation(NodeFragment(definition.kind,
                node=ScriptNode(component=CapabilityRef(definition.id,definition.version))),definition))
        }
        val iterate=FlowCapabilities.definitions.single { it.script?.provider==FlowCapabilities.APPLICATION_SET }
        assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(iterate.kind,node=iterate.script),null))
        assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(iterate.kind,
            node=ScriptNode(component=CapabilityRef(iterate.id,iterate.version))),iterate))
        // A custom component exposes only its declared inputs, even with a stale native provider.
        val custom=ApplicationSetCapabilities.definitions.first().copy(id="custom.fixed-application-set",parameters=emptyList())
        assertEquals(NodePresentation.SHEET,nodePresentation(NodeFragment(custom.kind,
            node=ScriptNode(provider=ApplicationSetCapabilities.CREATE,component=CapabilityRef(custom.id,custom.version))),custom))
        val longCustom=custom.copy(parameters=listOf(ParameterField("notes","Notes",multiline=true)))
        assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(longCustom.kind,
            node=ScriptNode(component=CapabilityRef(longCustom.id,longCustom.version))),longCustom))
    }
    @Test fun executionDomainsUseDedicatedPagesForBothKindsAndComponents() {
        ExecutionDomains.definitions.forEach { d ->
            assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(d.kind,node=d.script),null))
            assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(d.kind,node=ScriptNode(component=CapabilityRef(d.id,d.version))),d))
        }
    }
    @Test fun systemStateFormsKeepNativeAndReferencedNodesInSheets() {
        SystemStateCapabilities.definitions.forEach { definition ->
            assertEquals(definition.id, NodePresentation.SHEET, nodePresentation(
                NodeFragment(definition.kind, node = requireNotNull(definition.script)), null))
            assertEquals(definition.id, NodePresentation.SHEET, nodePresentation(
                NodeFragment(definition.kind, node = ScriptNode(component = CapabilityRef(definition.id, definition.version))), definition))
        }
    }
    @Test fun keyGesturesUseSimpleSheetAndNestedCollectionsUsePages() {
        KeyTriggers.definitions.forEach {definition->
            val spec=requireNotNull(definition.trigger)
            val expected=NodePresentation.PAGE
            assertEquals(expected,nodePresentation(NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(spec=spec)),null))
            assertEquals(expected,nodePresentation(NodeFragment(CapabilityKind.TRIGGER,trigger=TriggerInstance(component=CapabilityRef(definition.id,1))),definition))
        }
    }
    @Test fun telephonyFiltersUsePagesForNativeAndComponentNodes() {
        TelephonyTriggers.definitions.forEach { definition ->
            val trigger = requireNotNull(definition.trigger)
            assertEquals(definition.name, NodePresentation.PAGE, nodePresentation(NodeFragment(CapabilityKind.TRIGGER, trigger = TriggerInstance(spec = trigger)), null))
            assertEquals(definition.name, NodePresentation.PAGE, nodePresentation(NodeFragment(CapabilityKind.TRIGGER,
                trigger = TriggerInstance(component = CapabilityRef(definition.id, definition.version))), definition))
        }
        val custom = TelephonyTriggers.definitions.first().copy(id = "custom.sms", parameters = listOf(ParameterField("sender", "发件人")))
        assertEquals(NodePresentation.SHEET, nodePresentation(NodeFragment(CapabilityKind.TRIGGER,
            trigger = TriggerInstance(component = CapabilityRef(custom.id, 1))), custom))
    }
    @Test fun systemControlsPreservePageAndDialogRoutingForEveryRegisteredCapability() {
        // AppInfo remains a separate page; twelve entries of this batch belong to SystemControls; the two editors belong to InputActions.
        // Text processing/regex (four entries) and sharing use pages; the other seven use sheets.
        assertTrue(AppInfoAction.PROVIDER in SystemControls.pages)
        assertEquals(54 + 12 + 14 + ApplicationCapabilities.definitions.size + SensorCapabilities.definitions.size + DeviceInteractions.definitions.size + StateConditions.definitions.size + ApplicationActions.definitions.size + SystemStateCapabilities.definitions.size + ApplicationServices.definitions.size + GlobalClipboardCapabilities.definitions.size,SystemControls.definitions.size)
        assertEquals(15 + 5 + 1 + DeviceInteractions.pages.size + ApplicationActions.pages.size + ApplicationServices.pages.size + GlobalClipboardCapabilities.pages.size,SystemControls.pages.size)
        assertEquals(setOf(DeviceAppControls.REMOVE_TASKS), DeviceAppControls.providers.intersect(SystemControls.pages))
        SystemControls.definitions.forEach { d ->
            val expected=if(d.script!!.provider in SystemControls.pages)NodePresentation.PAGE else NodePresentation.SHEET
            assertEquals(d.name,expected,nodePresentation(NodeFragment(d.kind,node=d.script),null))
            assertEquals(d.name,expected,nodePresentation(NodeFragment(d.kind,node=ScriptNode(component=CapabilityRef(d.id,d.version))),d))
        }
    }
    @Test fun connectivityFormsUseTwoPagesAndSixteenSimpleDialogsForDirectAndComponentNodes() {
        ConnectivityCapabilities.definitions.forEach { d ->
            val expected=if(d.script!!.provider in ConnectivityCapabilities.connections) NodePresentation.PAGE else NodePresentation.SHEET
            assertEquals(d.id,expected,nodePresentation(NodeFragment(d.kind,node=d.script),null))
            assertEquals(d.id,expected,nodePresentation(NodeFragment(d.kind,node=ScriptNode(component=CapabilityRef(d.id,d.version))),d))
        }
    }
    @Test fun inputActionsUsePagesForBothNativeAndComponentInstances() {
        assertEquals(6,InputActions.definitions.size)
        InputActions.definitions.forEach { d ->
            assertEquals(d.name,NodeFragment(d.kind,node=d.script).title)
            assertTrue(NodeFragment(d.kind,node=d.script).preview.isNotEmpty())
            val expected=if(d.script!!.provider==InputActions.EDIT_FOCUSED)NodePresentation.SHEET else NodePresentation.PAGE
            assertEquals(d.id,expected,nodePresentation(NodeFragment(d.kind,node=d.script),null))
            assertEquals(d.id,expected,nodePresentation(NodeFragment(d.kind,node=ScriptNode(component=CapabilityRef(d.id,d.version))),d))
        }
    }
    @Test fun recoveredFourteenCapabilitiesUseTheSameNativeAndComponentDraftRoutes() {
        val definitions=(SystemControls.definitions+InputActions.definitions).filter { it.script?.provider in ContentCommandCapabilities.providers }
        assertEquals(14,definitions.size)
        definitions.forEach { definition ->
            val provider=definition.script!!.provider
            val expected=if(provider in TextCapabilities.providers || provider==ShareContent.ID || provider==InputActions.EDIT_NODE)NodePresentation.PAGE else NodePresentation.SHEET
            assertEquals(provider,expected,nodePresentation(NodeFragment(definition.kind,node=definition.script),null))
            assertEquals(provider,expected,nodePresentation(NodeFragment(definition.kind,node=ScriptNode(component=CapabilityRef(definition.id,definition.version))),definition))
        }
    }
    @Test fun screenshotOptionsAndComponentInstancesUseTheSharedPage() {
        val definition=ScreenshotAction.definition
        assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(CapabilityKind.ACTION,node=definition.script),null))
        assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(CapabilityKind.ACTION,node=ScriptNode(
            component=CapabilityRef(definition.id,definition.version))),definition))
    }
    @Test fun dialogActionsUsePagesAndKeepAllFiveCatalogEntries() {
        assertEquals(5,DialogCapabilities.definitions.size)
        DialogCapabilities.definitions.forEach { assertEquals(NodePresentation.PAGE,nodePresentation(NodeFragment(CapabilityKind.ACTION,node=it.script),null)) }
    }
    @Test fun variableOperationsChoosePresentationFromActualFormComplexity() {
        VariableCapabilities.definitions.forEach { definition ->
            val provider=requireNotNull(definition.script).provider
            val complex=if(provider.startsWith("dictionary."))setOf("create","set","setEntry","compareEntry")else setOf("create","set","update","compare")
            val expected=if(provider.substringAfterLast('.') in complex)NodePresentation.PAGE else NodePresentation.SHEET
            assertEquals(definition.id,expected,nodePresentation(NodeFragment(definition.kind,node=definition.script),null))
            assertEquals(definition.id,expected,nodePresentation(NodeFragment(definition.kind,node=ScriptNode(component=CapabilityRef(definition.id,definition.version))),definition))
        }
    }
    @Test fun customLongFormsUsePagesWhileSmallParametersUseSheets() {
        val fragment=NodeFragment(CapabilityKind.ACTION,node=ScriptNode(component=CapabilityRef("custom",1)))
        val definition=CapabilityDefinition(parameters=listOf(ParameterField("name","名称")))
        assertEquals(NodePresentation.SHEET,nodePresentation(fragment,definition))
        assertEquals(NodePresentation.PAGE,nodePresentation(fragment,definition.copy(parameters=listOf(ParameterField("code","代码",multiline=true)))))
    }
    @Test fun filteredBuiltinsExposeNativeFieldsWithoutUnwrappingCustomComponents() {
        val providers = StateTriggers.ids + DeviceTriggers.ids + ScreenTriggers.ids + TimeTriggers.ids +
            setOf(ScreenshotTriggers.ID, Providers.AUTHENTICATION, Providers.CREDENTIAL,
                Providers.BROADCAST, Providers.SETTING, ScreenContent.WATCH)
        val definitions = providers.map { provider ->
            BuiltinCapabilities.definitions.first { it.trigger?.provider == provider }
        }
        for (definition in definitions) {
            val reference = NodeFragment(CapabilityKind.TRIGGER, trigger = TriggerInstance(
                component = CapabilityRef(definition.id, definition.version)))
            assertEquals(definition.trigger, builtinFilteredTriggerTemplate(reference, definition))
            assertNotNull(reference.component)
            assertNull(builtinFilteredTriggerTemplate(reference.copy(trigger = reference.trigger!!.copy(component = null)), definition))
            val native = reference.copy(trigger = reference.trigger!!.copy(spec = definition.trigger!!, component = null))
            assertEquals(nodePresentation(native, null), nodePresentation(reference, definition))
            assertEquals(definition.trigger, nativeFieldEditorSpec(reference, definition))
            assertEquals(definition.trigger, nativeFieldEditorSpec(native, null))
            if (definition.trigger!!.provider == ScreenContent.WATCH) {
                assertEquals(NodePresentation.PAGE, nodePresentation(reference, definition))
                assertEquals(JsonPrimitive("EVERY_CHANGE"), definition.trigger!!.configuration["mode"])
                assertEquals(JsonPrimitive("APPEARED_OR_CHANGED"), definition.trigger!!.configuration["occurrence"])
            }
            assertNull(builtinFilteredTriggerTemplate(reference, definition.copy(version = definition.version + 1)))
            assertNull(builtinFilteredTriggerTemplate(reference, definition.copy(id = "custom.auth")))
            assertNull(builtinFilteredTriggerTemplate(reference, definition.copy(parameters = listOf(ParameterField("custom", "Custom")))))
        }
    }

    @Test fun methodHookReferencesUseTheFullEditorAndExactPinnedTemplate() {
        val definition = BuiltinCapabilities.definitions.single { it.trigger?.provider == Providers.HOOK }
        val reference = NodeFragment(CapabilityKind.TRIGGER, trigger = TriggerInstance(
            id = "owned-hook", enabled = false,
            spec = TriggerSpec(provider = Providers.SETTING),
            component = CapabilityRef(definition.id, definition.version)))
        assertEquals(definition.trigger, hookEditorSpec(reference))
        assertEquals(NodePresentation.PAGE, nodePresentation(reference, definition))
        val custom = definition.copy(id = "custom.hook")
        assertNull(hookEditorSpec(reference.copy(trigger = reference.trigger!!.copy(
            component = CapabilityRef(custom.id, custom.version))), custom))
        assertNull(hookEditorSpec(reference, definition.copy(version = definition.version + 1)))
        assertNull(hookEditorSpec(reference, definition.copy(id = "custom.hook")))
        assertNull(hookEditorSpec(reference, definition.copy(parameters = listOf(ParameterField("input", "Input")))))
        assertNull(hookEditorSpec(reference.copy(trigger = reference.trigger!!.copy(
            component = CapabilityRef(definition.id, definition.version + 1)))))
        val originalHook = HookSpec(packageName = "owned.test", processName = "owned.test:worker",
            className = "owned.Test", methodName = "value", parameterTypes = listOf("int"),
            returnType = "int", phase = Phase.BEFORE, mode = HookMode.MUTATE,
            priority = 12, callbackBudgetMs = 9,
            expressions = listOf(HookExpression("42", "answer", "owned-expression")))
        val native = reference.copy(trigger = reference.trigger!!.copy(component = null,
            spec = TriggerSpec(hook = originalHook)))
        assertEquals(originalHook, hookEditorSpec(native)?.hook)
        assertEquals(NodePresentation.PAGE, nodePresentation(native, null))
        assertNull(hookEditorSpec(native.copy(trigger = native.trigger!!.copy(spec = TriggerSpec(provider = Providers.SETTING)))))
    }

}
