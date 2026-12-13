package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.ExternalAttachmentStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import com.hewei.hukori.ipc.IHukoriExternalReceipt
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Isolated manager only. No framework connection, enabled rules, Hooks or action execution. */
object ExternalTriggerDeviceChecks {
    /** UI-only routing may use a secondary real phone; never runs external ingress or Provider checks. */
    @JvmStatic fun runUiOnly(runner:Instrumentation) {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.external.editorcheck","com.hewei.hukori.externalaudit.editorcheck"))
        val output=File(runner.targetContext.getExternalFilesDir(null),"external-ui-${System.currentTimeMillis()}").apply { mkdirs() }
        val result=JSONObject().put("scope","Pure UI rendering, accessibility ordering and owned drafts only; no external events or system effects")
        try { result.put("ui",ExternalTriggerUiChecks.run(runner,output));result.put("passed",true) }
        catch(error:Throwable) { result.put("passed",false);result.put("error",android.util.Log.getStackTraceString(error)) }
        File(output,"result.json").writeText(result.toString(2))
        runner.finish(if(result.optBoolean("passed"))Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply {
            putString("stream",result.toString(2));putString("evidence",output.absolutePath)
        })
    }
    @JvmStatic fun run(runner:Instrumentation) {
        val context=runner.targetContext
        check(context.packageName in setOf("com.hewei.hukori.external.editorcheck","com.hewei.hukori.externalaudit.editorcheck"))
        val repo=(context.applicationContext as HukoriApplication).repository
        val output=File(context.getExternalFilesDir(null),"external-${System.currentTimeMillis()}").apply { mkdirs() }
        val passed=JSONArray();val failed=JSONArray()
        fun test(name:String,block:suspend ()->Unit) {
            try { runBlocking { block() };passed.put(name) }
            catch(t:Throwable) { failed.put(JSONObject().put("name",name).put("error",android.util.Log.getStackTraceString(t))) }
        }
        fun key()="context-menu:${UUID.randomUUID()}"
        fun entry()=ContextMenuEntry(UUID.randomUUID().toString(),"自有测试菜单")
        val initial=repo.contextMenus.value
        test("child_confirm_then_parent_cancel_never_publishes") {
            val drafts=ContextMenuDrafts(repo);val root=drafts.load(key());val child=root.child()
            val item=entry();child.update(child.current.copy(entries=child.current.entries+item));child.confirm()
            check(root.current.entries.contains(item));check(repo.contextMenus.value==initial)
            root.discard();check(repo.contextMenus.value==initial)
            check(runCatching { child.update(initial) }.isFailure)
        }
        test("pristine_child_keeps_parent_identity_across_recovery") {
            val rootKey=key();val originals=ContextMenuDrafts(repo)
            val root=originals.load(rootKey);val item=entry();root.update(root.current.copy(entries=initial.entries+item))
            val child=root.child()
            val fresh=ContextMenuDrafts(repo,CommandEditStore(context,repo));val recovered=fresh.load(child.key)
            check(recovered.command.recovery.value!=null)
            check(runCatching { recovered.confirm() }.isFailure)
            recovered.restoreRecovery()
            check(recovered.parent==rootKey && recovered.current.entries.contains(item))
            recovered.confirm()
            val restoredParent=fresh.load(rootKey)
            check(restoredParent.current.entries.contains(item) && repo.contextMenus.value==initial)
            restoredParent.discard();root.discard()
        }
        test("child_recovery_restores_ancestry_but_requires_parent_confirmation") {
            val originals=ContextMenuDrafts(repo);val root=originals.load(key());val child=root.child()
            val grandchild=child.child();val item=entry()
            grandchild.update(grandchild.current.copy(entries=grandchild.current.entries+item));grandchild.command.flush()
            val fresh=ContextMenuDrafts(repo,CommandEditStore(context,repo));val recovered=fresh.load(grandchild.key)
            recovered.restoreRecovery();recovered.confirm()
            val owner=fresh.load(child.key);check(owner.current.entries.contains(item));owner.confirm()
            check(fresh.load(root.key).current.entries.contains(item) && repo.contextMenus.value==initial)
            fresh.load(root.key).discard();root.discard()
        }
        test("changed_parent_rejects_stale_child") {
            val root=ContextMenuDrafts(repo).load(key());val child=root.child()
            root.update(root.current.copy(entries=root.current.entries+entry()))
            child.update(child.current.copy(entries=child.current.entries+entry()))
            check(runCatching { child.confirm() }.isFailure)
            check(!child.closed && repo.contextMenus.value==initial);root.discard()
        }
        test("root_confirmation_is_explicit_and_single_use") {
            val root=ContextMenuDrafts(repo).load(key());val item=entry()
            root.update(root.current.copy(entries=initial.entries+item));root.confirm()
            check(repo.contextMenus.value.entries.contains(item) && root.closed)
            check(runCatching { root.confirm() }.isFailure)
            repo.saveContextMenus(initial,repo.generation.value)
        }
        test("attachment_provider_read_only_and_private_path_boundary") {
            val id=UUID.randomUUID().toString();val files=ExternalAttachmentStore(File(context.filesDir,"external-shares"))
            files.create(id);files.file(id,0).writeText("owned-external-attachment")
            val uri=Uri.parse("content://${context.packageName}.external-shares/$id/0")
            try {
                check(context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }=="owned-external-attachment")
                check(runCatching { context.contentResolver.openFileDescriptor(uri,"w")?.close() }.isFailure)
                check(runCatching { context.contentResolver.openInputStream(uri.buildUpon().appendQueryParameter("path","private").build())?.close() }.isFailure)
                check(runCatching { context.contentResolver.openInputStream(Uri.parse("content://${context.packageName}.external-shares/$id/16"))?.close() }.isFailure)
            } finally { files.release(id) }
        }
        test("external_tokens_stay_local_and_are_tag_scoped") {
            val tag="owned-${UUID.randomUUID()}";val link=repo.external.link(tag);val call=ExternalTriggers.parseCall(link)
            check(call.tag==tag && repo.external.verify("call:$tag",call.token))
            check(!repo.external.verify("call:other",call.token) && !call.publicUri.contains(call.token))
        }
        test("real_intent_ingress_text_lists_validation_and_external_parameters") {
            val previous=repo.runtime.value
            val submissions=java.util.concurrent.CopyOnWriteArrayList<TriggerEvent>()
            val fixture=object:EditorUiChecks.FakeRuntime(repo) {
                override fun getActiveExternalOccurrences()=Wire.json.encodeToString(ExternalOccurrenceSnapshot("owned-external-audit",emptyList()))
                override fun submitExternal(payload:String,receipt:IHukoriExternalReceipt) {
                    val event=Wire.json.decodeFromString<TriggerEvent>(payload)
                    submissions+=event
                    receipt.onChanged(Wire.json.encodeToString(ExternalReceipt(event.id,complete=true,revision=1)))
                }
            }.apply { protocol=com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION }
            val observers=ArrayList<(ExternalReceipt)->Unit>()
            suspend fun receive(intent:Intent):ExternalReceipt {
                val result=CompletableDeferred<ExternalReceipt>()
                val observer:(ExternalReceipt)->Unit={ if(it.complete)result.complete(it) }
                observers+=observer
                val id=UUID.randomUUID().toString()
                repo.external.receive(intent,"owned.source",observer,id).join()
                return withTimeout(3000) { result.await() }.also { check(it.id==id && observers.contains(observer)) }
            }
            repo.runtime.value=fixture
            try {
                val multiple=Intent(Intent.ACTION_SEND_MULTIPLE).setType("text/plain")
                    .putCharSequenceArrayListExtra(Intent.EXTRA_TEXT,arrayListOf<CharSequence>("第一段","https://example.com/第二段","第三段😀"))
                check(receive(multiple).error==null)
                check(submissions.last().values["sharedText"]==JsonPrimitive("第一段\nhttps://example.com/第二段\n第三段😀"))
                for(action in listOf(Intent.ACTION_SEND,Intent.ACTION_SEND_MULTIPLE)) {
                    check(receive(Intent(action).setType("text/plain").putExtra(Intent.EXTRA_TEXT,"单文本兼容")).error==null)
                    check(submissions.last().values["sharedText"]==JsonPrimitive("单文本兼容"))
                }
                val before=submissions.size
                check(receive(Intent(Intent.ACTION_SEND_MULTIPLE).putCharSequenceArrayListExtra(Intent.EXTRA_TEXT,
                    arrayListOf<CharSequence>("x".repeat(ExternalTriggers.MAX_TEXT),"y"))).error!=null)
                check(receive(Intent(Intent.ACTION_SEND_MULTIPLE).putIntegerArrayListExtra(Intent.EXTRA_TEXT,arrayListOf(1))).error!=null)
                check(submissions.size==before)
                val tag="owned-ingress-${UUID.randomUUID()}"
                val call=ExternalTriggers.parseCall(repo.external.link(tag))
                val params=buildJsonObject { put("url","independent");put("nested",buildJsonObject { put("count",2) }) }
                val link=ExternalTriggers.callLink(tag,call.token,params)
                check(receive(Intent(Intent.ACTION_VIEW,Uri.parse(link))).error==null)
                val event=submissions.last()
                check(event.provider==ExternalTriggers.CALL && event.values["callParams"]==params && "url" !in event.values)
                check(!requireNotNull(event.values["callUri"]).toString().contains(call.token))
                val url="https://example.com/audit?q=first%20second#end"
                check(receive(Intent(Intent.ACTION_VIEW,Uri.parse(url))).error==null)
                check(submissions.last().values["url"]==JsonPrimitive(url))
                check(submissions.all { it.values["sourceAppPkg"]==JsonPrimitive("owned.source") })
            } finally { repo.runtime.value=previous;observers.clear() }
        }
        var uiResult:JSONObject?=null
        test("external_forms_and_menu_order_ui") { uiResult=ExternalTriggerUiChecks.run(runner,output) }
        val result=JSONObject().put("ui",uiResult).put("passed",passed).put("failed",failed)
            .put("scope","Owned manager Intent parsing with fixture receipts, persistence and provider; real runtime execution, other-UID grants, full UI geometry and performance unverified")
        File(output,"result.json").writeText(result.toString(2))
        runner.finish(if(failed.length()==0)Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply {
            putString("stream",result.toString(2));putString("evidence",output.absolutePath)
        })
    }
}
