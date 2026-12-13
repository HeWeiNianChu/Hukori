package com.hewei.hukori.store

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class SystemBarMigrationCodecTest {
    private fun hide()=ScriptNode(provider=SystemBars.STATUS_HIDE,configuration=mapOf("cutout" to JsonPrimitive("PRESERVE")))
    private fun bars(rule:RuleDefinition)=NodeTree.walk(rule.actions).filter{it.provider==SystemBars.STATUS_HIDE}
    private fun cutout(node:ScriptNode)=SystemBars.spec(SystemControls.parse(node)).cutout

    @Test fun legacyStoredBytesMigrateAndExplicitChoiceSurvivesResaveAndShare() {
        // Build genuinely unversioned storage, bypassing the current encoder migration.
        val legacy=P.Rule.newBuilder().setSchema(2).setCard(P.Card.newBuilder().setId("legacy-bars").setName("bars"))
            .setAutomatic(false).addActions(P.Node.newBuilder().setId("status").setEnabled(true)
                .setProvider(SystemBars.STATUS_HIDE).setTimeoutMs(5000)
                .setConfigurationJson(ByteString.copyFromUtf8("{\"cutout\":\"PRESERVE\"}"))).build()
        val migrated=RuleCodec.decode(legacy)
        assertEquals(SystemBarCutout.EXTEND,cutout(migrated.actions.single()))
        val chosen=migrated.copy(actions=migrated.actions.map { it.copy(configuration=it.configuration+("cutout" to JsonPrimitive("PRESERVE"))) })
        val stored=RuleCodec.decode(RuleCodec.encode(chosen))
        assertEquals(SystemBarCutout.PRESERVE,cutout(stored.actions.single()))
        val preview=CommandTransfer.parse(CommandTransfer.export(listOf(stored)))
        assertTrue(preview.issues.toString(),preview.canImport)
        val imported=CommandTransfer.materialize(preview).rules.single()
        assertEquals(SystemBarCutout.PRESERVE,cutout(imported.actions.single()))
        assertNotEquals(stored.actions.single().id,imported.actions.single().id)
    }

    @Test fun nestedFlowDialogAndNotificationCallbacksMigrateWithoutChangingTheirContainers() {
        val dialog=ScriptNode(provider=DialogCapabilities.provider(DialogKind.ALERT),configuration=DialogCapabilities.config(
            DialogSpec(buttons=listOf(DialogButton(actions=listOf(DialogActionStep(node=hide())))))))
        val notification=ScriptNode(provider=SystemControls.POST,configuration=NotificationSpecs.config(
            NotificationSpec(title="migration",bodyActions=listOf(DialogActionStep(node=hide())),
                buttons=listOf(NotificationButton(actions=listOf(DialogActionStep(node=dialog)))))))
        val flow=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(
            branches=listOf(FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),
                block=FlowBlock(listOf(hide(),notification)))))))
        val original=RuleDefinition(hook=null,actions=listOf(flow))
        val migrated=RuleCodec.decode(RuleCodec.encode(original))
        assertEquals(3,bars(migrated).size)
        assertTrue(bars(migrated).all{cutout(it)==SystemBarCutout.EXTEND})
        assertEquals(original.actions.single().id,migrated.actions.single().id)
        assertTrue(bars(original).all{SystemBars.LAYOUT_VERSION !in it.configuration})
        val notice=NodeTree.walk(migrated.actions).single{it.provider==SystemControls.POST}
        assertEquals(1,NotificationSpecs.parse(notice).version)
        val preview=CommandTransfer.parse(CommandTransfer.export(listOf(migrated)))
        assertTrue(preview.issues.toString(),preview.canImport)
        assertTrue(bars(CommandTransfer.materialize(preview).rules.single()).all{cutout(it)==SystemBarCutout.EXTEND})
    }
}
