package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.ScriptDiagnostics
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Only owned local storage; never runs scripts or connects to framework processes. */
object EditSessionDeviceChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.motion.editorcheck", "com.hewei.hukori.uistate.editorcheck", "com.hewei.hukori.workbench.editorcheck"))
        val context = runner.targetContext
        val repo = (context.applicationContext as HukoriApplication).repository
        val output = File(context.getExternalFilesDir(null), "edit-session-${System.currentTimeMillis()}").apply { mkdirs() }
        val passed = JSONArray(); val failed = JSONArray(); val ids = mutableListOf<String>()
        fun fixture(): RuleDefinition = RuleDefinition(id = "owned-edit-${UUID.randomUUID()}", name = "保存语义验证", hook = null,
            actions = listOf(ScriptNode(source = "1 + 2"))).commandContent().also { ids += it.id; repo.save(it) }
        fun test(name: String, block: suspend () -> Unit) {
            try { runBlocking { block() }; passed.put(name) }
            catch (error: Throwable) { failed.put(JSONObject().put("name", name).put("error", android.util.Log.getStackTraceString(error))) }
        }
        test("opening_and_checkpoint_do_not_modify_saved_rule") {
            val original = fixture(); val session = repo.edits.open(original.id, original, true)
            check(!session.modified && session.recovery.value == null)
            session.checkpointImmediately(); session.flush()
            check(repo.getRule(original.id) == original && !session.modified)
            session.discard()
        }
        test("typing_code_only_creates_recovery_not_parent_or_formal_save") {
            val original = fixture(); val session = repo.edits.open(original.id, original, true)
            session.checkpointNode(original.actions.single(), original.actions.single().copy(source = "4 + 5"), false, -1); session.flush()
            check(session.working.value == original && repo.getRule(original.id) == original)
            session.forgetNode(original.actions.single().id, -1); session.flush(); check(!session.modified)
            session.discard()
        }
        test("code_apply_then_command_discard_keeps_formal_version") {
            val original = fixture(); val session = repo.edits.open(original.id, original, true)
            session.applyNode(original.actions.single(), original.actions.single().copy(source = "6 + 7"), false, -1)
            check(session.working.value.actions.single().source == "6 + 7")
            check(repo.getRule(original.id) == original)
            session.discard(); Thread.sleep(650)
            val reopened = CommandEditStore(context, repo).obtain(original.id)
            check(reopened.working.value == original && reopened.recovery.value == null); reopened.discard()
        }
        test("whole_command_commit_includes_child_changes_only_once") {
            val original = fixture(); val session = repo.edits.open(original.id, original, true)
            session.update(original.copy(name = "明确保存", description = "子页修改", color = "green"))
            session.applyNode(original.actions.single(), original.actions.single().copy(source = "8 + 9"), false, -1)
            session.commit()
            val saved = repo.getRule(original.id)
            check(saved.name == "明确保存" && saved.color == "green" && saved.actions.single().source == "8 + 9")
            check(session.closed)
        }
        test("discard_cancels_late_recovery_writes") {
            val original = fixture(); val session = repo.edits.open(original.id, original, true)
            repeat(30) { session.update(original.copy(name = "临时 $it")); session.checkpointImmediately() }
            session.discard(); Thread.sleep(700)
            val reopened = CommandEditStore(context, repo).obtain(original.id)
            check(reopened.working.value == original && reopened.recovery.value == null); reopened.discard()
        }
        test("recovery_is_opt_in_and_never_publishes") {
            val original = fixture(); val interrupted = repo.edits.open(original.id, original, true)
            interrupted.update(original.copy(description = "中断的编辑"))
            interrupted.checkpointNode(original.actions.single(), original.actions.single().copy(source = "recovered"), false, -1)
            interrupted.flush()
            val fresh = CommandEditStore(context, repo).obtain(original.id)
            check(fresh.working.value == original && fresh.recovery.value != null)
            fresh.restoreRecovery()
            check(fresh.modified && fresh.working.value.description == "中断的编辑" && fresh.working.value.actions.single().source == "recovered")
            check(repo.getRule(original.id) == original)
            fresh.discard(); interrupted.discard()
        }
        test("declined_recovery_does_not_reappear") {
            val original = fixture(); val interrupted = repo.edits.open(original.id, original, true)
            interrupted.update(original.copy(name = "不要恢复")); interrupted.flush()
            val fresh = CommandEditStore(context, repo).obtain(original.id)
            check(fresh.recovery.value != null); fresh.declineRecovery()
            val again = CommandEditStore(context, repo).obtain(original.id)
            check(again.recovery.value == null && again.working.value == original)
            again.discard(); fresh.discard(); interrupted.discard()
        }
        test("legacy_rule_and_node_drafts_require_explicit_recovery") {
            val original = fixture(); val node = original.actions.single()
            repo.writeDraftNow(original.id, Wire.json.encodeToString(original.copy(description = "旧草稿")))
            val key = "node:${node.id}"
            val file = File(context.filesDir, "editor-drafts/${ScriptDiagnostics.fingerprint(key)}.json")
            file.parentFile!!.mkdirs(); file.writeText(Wire.json.encodeToString(node.copy(source = "legacy")))
            val session = CommandEditStore(context, repo).obtain(original.id)
            check(session.working.value == original && session.recovery.value != null)
            session.restoreRecovery(); check(session.working.value.actions.single().source == "legacy")
            check(repo.getRule(original.id) == original); session.discard()
        }
        test("returning_to_baseline_removes_dirty_state") {
            val original = fixture(); val session = repo.edits.open(original.id, original, true)
            session.update(original.copy(name = "编辑")); check(session.modified)
            session.update(original); check(!session.modified)
            session.checkpointNode(original.actions.single(), original.actions.single(), false, -1)
            check(!session.modified); session.discard()
        }
        test("save_conflict_retains_work_and_preserves_external_change") {
            val original = fixture(); val session = repo.edits.open(original.id, original, true)
            session.update(original.copy(name = "本次修改"))
            repo.save(original.copy(description = "外部修改"))
            check(runCatching { session.commit() }.isFailure)
            check(!session.closed && session.modified && repo.getRule(original.id).description == "外部修改")
            session.discard()
        }
        test("restored_old_recovery_does_not_overwrite_new_formal_content") {
            val original = fixture(); val interrupted = repo.edits.open(original.id, original, true)
            interrupted.update(original.copy(name = "旧恢复副本")); interrupted.flush()
            repo.save(original.copy(description = "恢复期间已有新版本"))
            val fresh = CommandEditStore(context, repo).obtain(original.id)
            fresh.restoreRecovery()
            check(runCatching { fresh.commit() }.isFailure)
            check(repo.getRule(original.id).description == "恢复期间已有新版本" && fresh.modified)
            fresh.discard(); interrupted.discard()
        }
        test("offline_checkpoint_is_silent_and_failed_save_keeps_work") {
            val original = fixture(); val session = repo.edits.open(original.id, original, true)
            session.update(original.copy(name = "离线编辑")); repo.connection.value = StoreConnectionState.READ_ONLY_CACHE
            try {
                session.flush(); check(session.error.value.isEmpty())
                check(runCatching { session.commit() }.isFailure); check(!session.closed && session.modified)
            } finally { repo.connection.value = StoreConnectionState.CONNECTED; session.discard() }
        }
        test("stale_node_apply_does_not_overwrite_parent_settings") {
            val original = fixture(); val node = original.actions.single(); val session = repo.edits.open(original.id, original, true)
            session.update(original.copy(actions = listOf(node.copy(continueOnError = true))))
            check(runCatching { session.applyNode(node, node.copy(source = "stale"), false, -1) }.isFailure)
            check(session.working.value.actions.single().continueOnError); session.discard()
        }
        test("hook_expression_apply_preserves_context_key") {
            val original = fixture().copy(hook = HookSpec(mode = HookMode.MUTATE, expressions = listOf(HookExpression("true", "captured"))))
            repo.save(original); val session = repo.edits.open(original.id, original, true)
            val node = ScriptNode(id = "expression:0", language = Language.MVEL, source = "true")
            session.applyNode(node, node.copy(source = "false"), false, 0)
            check(session.working.value.hook!!.expressions.single() == HookExpression("false", "captured")); session.discard()
        }
        test("multiple_trigger_expressions_keep_independent_recovery_slots") {
            val first = HookSpec(mode = HookMode.MUTATE, expressions = listOf(HookExpression("true", "first")))
            val second = first.copy(expressions = listOf(HookExpression("true", "second")))
            val original = fixture().copy(hook = null, automatic = true, triggers = listOf(
                TriggerInstance(id = "first", spec = TriggerSpec(hook = first)),
                TriggerInstance(id = "second", spec = TriggerSpec(hook = second))))
            repo.save(original)
            val session = repo.edits.open(original.id, original, true)
            val node = ScriptNode(id = "expression:0", language = Language.MVEL, source = "true")
            session.checkpointNode(node, node.copy(source = "false"), false, 0, "first")
            session.checkpointNode(node, node.copy(source = "1 == 1"), false, 0, "second")
            session.flush()
            val fresh = CommandEditStore(context, repo).obtain(original.id)
            check(fresh.recovery.value!!.nodes.size == 2)
            fresh.restoreRecovery()
            val values = fresh.working.value.triggerInstances().map { it.spec.hook!!.expressions.single() }
            check(values == listOf(HookExpression("false", "first"), HookExpression("1 == 1", "second")))
            check(repo.getRule(original.id) == original)
            fresh.discard(); session.discard()
        }
        test("new_command_discard_does_not_publish_or_restore") {
            val key = "new-owned-${System.nanoTime()}"
            val baseline = RuleDefinition(name = "", actions = emptyList(), hook = null)
            val session = repo.edits.open(key, baseline, false)
            session.update(baseline.copy(name = "未保存的新指令")); session.flush(); session.discard()
            check(runCatching { repo.getRule(baseline.id) }.isFailure)
            val fresh = CommandEditStore(context, repo).obtain(key)
            check(fresh.working.value.name.isEmpty() && fresh.recovery.value == null)
            fresh.discard()
        }
        runCatching { repo.deleteRules(ids.toSet()) }
        File(output, "result.json").writeText(JSONObject().put("passed", passed).put("failed", failed).toString(2))
        runner.finish(if (failed.length() == 0) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putInt("passed", passed.length()); putInt("failed", failed.length()); putString("failures", failed.toString()); putString("directory", output.path)
        })
    }
}
