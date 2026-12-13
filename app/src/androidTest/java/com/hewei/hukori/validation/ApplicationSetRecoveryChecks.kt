package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.data.ApplicationSetDraftKeys
import com.hewei.hukori.data.ApplicationSetMemberDraft
import com.hewei.hukori.data.CommandEditSession
import com.hewei.hukori.model.RuleDefinition
import com.hewei.hukori.model.ScriptNode
import kotlinx.serialization.json.JsonPrimitive
import com.hewei.hukori.model.ApplicationSetCapabilities
import com.hewei.hukori.model.ApplicationSetsSettings
import com.hewei.hukori.model.Wire
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Two separate owned processes; Instrumentation.finish ends the first before the host starts the next. */
object ApplicationSetRecoveryChecks {
    @JvmStatic fun run(runner: Instrumentation, stage: String, token: String) {
        check(runner.targetContext.packageName == "com.hewei.hukori.applicationsetshewei.editorcheck")
        require(stage in setOf("prepare", "verify"))
        require(UUID.fromString(token).toString() == token)
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val directory = File(app.getExternalFilesDir(null), "application-sets-recovery-$token").apply { mkdirs() }
        val marker = File(directory, "prepared.json")
        val parent = "hukori-application-sets-recovery-$token"
        val confirmedId = UUID.nameUUIDFromBytes("$token:confirmed".toByteArray()).toString()
        val pendingId = UUID.nameUUIDFromBytes("$token:pending".toByteArray()).toString()
        val owned = setOf(confirmedId, pendingId)
        val identity = "${android.os.Process.myPid()}:${File("/proc/self/stat").readText().substringAfterLast(") ").trim().split(Regex("\\s+"))[19]}"
        val report = JSONObject().put("stage", stage).put("process", identity).put("token", token)
        var original: ApplicationSetsSettings? = null
        var failure: Throwable? = null
        var leavePrepared = false
        val fieldKey="application-field-picker:$token"
        val fieldText="hukori.recovery.first\n\nhukori.recovery.second\n"
        val fieldInitial=RuleDefinition(id=fieldKey,automatic=false,hook=null,actions=listOf(
            ScriptNode(id="selection",configuration=mapOf("packageNames" to JsonPrimitive("hukori.recovery.initial")))))
        var fieldDraft:CommandEditSession?=null
        fun expected(name: String) = ApplicationSetMemberDraft(workingName=name,
            workingDescription="恢复描述 / $name", workingPackages=listOf("hukori.recovery.uninstalled", "hukori.recovery.second"))
        try {
            check(repo.publish()) { "Owned Store is unavailable" }
            runBlocking {
                if (stage == "prepare") {
                    check(!marker.exists()) { "A recovery run with this token already exists" }
                    original = repo.applicationSets.value
                    check(owned.none { original!!.find(it) != null })
                    check(repo.loadDraft(parent) == null)
                    marker.writeText(JSONObject().put("process", identity).put("token", token)
                        .put("baseline", Wire.json.encodeToString(original!!)).toString(2))
                    val manager = repo.openApplicationSetManagementDraft(parent)
                    repo.openApplicationSetMemberDraft(parent, confirmedId, true)
                    repo.updateApplicationSetMemberDraft(parent, confirmedId, expected("已确认子草稿"))
                    repo.applyApplicationSetMemberDraft(parent, confirmedId)
                    repo.openApplicationSetMemberDraft(parent, pendingId, true)
                    repo.updateApplicationSetMemberDraft(parent, pendingId, expected("尚未确认子草稿"))
                    repo.flushDrafts()
                    check(repo.pendingDrafts.value == 0)
                    check(manager.value.working.find(confirmedId)?.description == expected("已确认子草稿").workingDescription)
                    check(manager.value.working.find(pendingId) == null)
                    check(repo.loadDraft(ApplicationSetDraftKeys.member(parent, pendingId)) != null)
                    check(repo.applicationSets.value == original)
                    fieldDraft=repo.edits.open(fieldKey,fieldInitial,false)
                    check(fieldDraft!!.recovery.value==null)
                    fieldDraft!!.update(fieldInitial.copy(actions=listOf(fieldInitial.actions.single().copy(
                        configuration=mapOf("packageNames" to JsonPrimitive(fieldText))))))
                    fieldDraft!!.flush()
                    leavePrepared = true
                    report.put("published", false).put("durableDrafts", true).put("fieldDraftDurable",true)
                } else {
                    val prepared = JSONObject(marker.readText())
                    check(prepared.getString("token") == token)
                    check(prepared.getString("process") != identity) { "Recovery did not use a different process" }
                    original = Wire.json.decodeFromString<ApplicationSetsSettings>(prepared.getString("baseline"))
                    check(repo.applicationSets.value == original) { "Unconfirmed drafts were published or baseline changed" }
                    val manager = repo.openApplicationSetManagementDraft(parent)
                    check(manager.value.baseline == original)
                    check(manager.value.working.find(confirmedId)?.name == "已确认子草稿")
                    check(manager.value.working.find(confirmedId)?.packages == expected("已确认子草稿").workingPackages)
                    check(manager.value.working.find(pendingId) == null)
                    val child = repo.openApplicationSetMemberDraft(parent, pendingId, true)
                    check(child.value == expected("尚未确认子草稿"))
                    check(repo.applicationSets.value == original)
                    repo.discardApplicationSetMemberDraft(parent, pendingId)
                    check(repo.loadDraft(ApplicationSetDraftKeys.member(parent, pendingId)) == null)
                    val reopened = repo.openApplicationSetMemberDraft(parent, pendingId, true)
                    check(reopened.value == ApplicationSetMemberDraft())
                    repo.updateApplicationSetMemberDraft(parent, pendingId, expected("明确重新确认"))
                    repo.applyApplicationSetMemberDraft(parent, pendingId)
                    check(repo.applicationSets.value == original)
                    repo.saveApplicationSetManagementDraft(parent)
                    check(repo.applicationSets.value.find(confirmedId)?.name == "已确认子草稿")
                    check(repo.applicationSets.value.find(pendingId)?.description == expected("明确重新确认").workingDescription)
                    check(repo.loadDraft(parent) == null)
                    check(repo.loadDraft(ApplicationSetDraftKeys.member(parent, pendingId)) == null)
                    check(runCatching {repo.updateApplicationSetMemberDraft(parent,pendingId,expected("late"))}.isFailure)
                    fieldDraft=repo.edits.open(fieldKey,fieldInitial,false)
                    check(fieldDraft!!.working.value==fieldInitial)
                    check(fieldDraft!!.recovery.value?.working?.actions?.single()?.configuration?.get("packageNames")==JsonPrimitive(fieldText))
                    fieldDraft!!.restoreRecovery()
                    check(fieldDraft!!.working.value.actions.single().configuration["packageNames"]==JsonPrimitive(fieldText))
                    check(repo.allCards().none {it.id==fieldKey}) {"Restoring field selection published a command"}
                    report.put("fieldDraftRecoveredExplicitly",true).put("fieldDraftNeverPublished",true)
                    report.put("restoredOnlyAsDraft", true).put("explicitConfirmationRequired", true)
                        .put("cancelledChildStaysDiscarded", true).put("oldProcess", prepared.getString("process"))
                }
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            if (!leavePrepared || failure != null) {
                fun cleanup(block: () -> Unit) {
                    runCatching(block).onFailure { error ->
                        if (failure == null) failure = error else failure!!.addSuppressed(error)
                    }
                }
                cleanup { runBlocking { fieldDraft?.discard() };repo.edits.retireClosed(fieldKey) }
                cleanup { runBlocking { repo.discardApplicationSetManagementDraft(parent) } }
                owned.filter { original != null && original!!.find(it) == null }.forEach { id ->
                    cleanup { if (repo.applicationSets.value.find(id) != null)
                        repo.mutateApplicationSets { ApplicationSetCapabilities.delete(it, id) } }
                }
                cleanup { repo.flushDrafts() }
                cleanup { original?.let { check(repo.applicationSets.value == it) { "Own recovery fixture cleanup changed baseline" } } }
            }
        }
        report.put("status", if (failure == null) "passed" else "failed")
            .put("preparedDraftsRetained", leavePrepared && failure == null)
        File(directory, "$stage.json").writeText(report.toString(2))
        failure?.let { File(directory, "$stage-failure.txt").writeText(it.stackTraceToString()) }
        runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", "HUKORI_APPLICATION_SETS_RECOVERY $stage ${if (failure == null) "passed" else "failed=${failure!!.message}"} dir=$directory\n")
        })
    }
}
