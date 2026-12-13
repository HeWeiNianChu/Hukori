package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.DeadlineExceeded
import com.hewei.hukori.runtime.PendingAction
import com.hewei.hukori.runtime.RunToken
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** Real Binder/service/provider checks in an owned package. No Hook activation; chooser targets the owned test receiver. */
object CapabilityBatchOwnedChecks {
    const val PACKAGE = CapabilityBatchUiChecks.PACKAGE
    @JvmStatic fun startup(runner: Instrumentation) {
        check(runner.targetContext.packageName == PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(runner.targetContext.cacheDir,"capability-batch-owned-uncaught.txt").writeText(error.stackTraceToString()) }
            Runtime.getRuntime().halt(2)
        }
    }
    @JvmStatic fun run(runner: Instrumentation, stage: String) {
        check(runner.targetContext.packageName == PACKAGE)
        val context=runner.targetContext
        val directory=File(context.getExternalFilesDir(null),"capability-batch-owned-${System.currentTimeMillis()}").apply { mkdirs() }
        val checks=JSONArray()
        val independentFailures=JSONArray()
        fun cancellationCheck(id: String, prefix: String, run: () -> JSONArray) {
            try {
                checks.put(JSONObject().put("id", id).put("results", run()))
            } catch (error: Throwable) {
                val evidence = directory.listFiles()?.filter { it.name.startsWith(prefix) && it.extension == "json" }.orEmpty()
                // Only continue after every started cancellation fixture proves cleanup.
                // Unknown/unfinished workers still stop the suite and retain ownership.
                check(evidence.isNotEmpty() && evidence.all {
                    JSONObject(it.readText()).optBoolean("cleanupCompleted", false)
                }) { "Cancellation failure has unconfirmed cleanup: $id / $error" }
                independentFailures.put(JSONObject().put("id", id).put("error", error.stackTraceToString())
                    .put("evidence", JSONArray(evidence.map { it.name })).put("cleanupCompleted", true))
            }
        }
        try {
            check(stage in setOf("full", "editors", "share")) { "Unknown owned check stage: $stage" }
            if (stage == "full") {
                fun process(text: String, options: Map<String, kotlinx.serialization.json.JsonElement>): String {
                    val plan = TextCapabilities.parse(ScriptNode(provider = TextCapabilities.PROCESS,
                        configuration = options + ("text" to JsonPrimitive(text))))
                    return TextCapabilities.execute(TextCapabilities.compile(plan)) as String
                }
                check(process("\u2003中文😀heLLo-WORLD\u00a0", mapOf("trimSpace" to JsonPrimitive(true),
                    "maxLength" to JsonPrimitive(5), "toPinyin" to JsonPrimitive(true), "case" to JsonPrimitive("UPPER"))) == "ZHONG WEN😀HE")
                check(process("ΟΣ.αΒ", mapOf("case" to JsonPrimitive("TITLE"))) == "Ος.Αβ")
                check(process("😀hello", mapOf("case" to JsonPrimitive("SENTENCE"))) == "😀hello")
                check(process("中文A，测试", mapOf("toPinyin" to JsonPrimitive(true))) == "zhong wenA，ce shi")
                checks.put("art-text-processing-unicode-trim-codepoint-order-pinyin-root-and-title-boundaries")
                checks.put(JSONObject().put("id", "owned-production-command-controls")
                    .put("results", CapabilityCommandChecks.run(context, directory)))
                val type=Class.forName("com.hewei.hukori.runtime.TextWorkerClient",true,context.classLoader)
                val client=type.getDeclaredConstructor(Context::class.java).apply { isAccessible=true }.newInstance(context)
                val execute=type.getDeclaredMethod("execute",Int::class.javaPrimitiveType,SystemControlPlan::class.java,RunToken::class.java).apply { isAccessible=true }
                val close=type.getDeclaredMethod("close").apply { isAccessible=true }
                val awaitClosed=type.getDeclaredMethod("awaitClosed",Long::class.javaPrimitiveType).apply { isAccessible=true }
                fun request(provider: String,text: String,pattern: String,replacement: String="",token: RunToken=RunToken()):PendingAction {
                    val plan=TextCapabilities.parse(ScriptNode(provider=provider,configuration=mapOf("text" to JsonPrimitive(text),"pattern" to JsonPrimitive(pattern),"replacement" to JsonPrimitive(replacement))))
                    return execute.invoke(client,Process.myUid()/100000,plan,token) as PendingAction
                }
                try {
                    val matches=request(TextCapabilities.REGEX_MATCH,"x ".repeat(1201),"x").future.get(10,TimeUnit.SECONDS) as Map<*,*>
                    check((matches["count"] as Number).toInt()==1201 && (matches["matches"] as List<*>).size==1201)
                    check(request(TextCapabilities.REGEX_REPLACE,"ab cd","(?<word>\\p{L}+)","[\${word}]").future.get(10,TimeUnit.SECONDS)=="[ab] [cd]")
                    check(request(TextCapabilities.REGEX_CONDITION,"abc","^d$").future.get(10,TimeUnit.SECONDS)==false)
                    checks.put("isolated-worker-real-binder-full-results-named-replacement-and-boolean")
                    val latencies = LongArray(64) {
                        val started = System.nanoTime()
                        check(request(TextCapabilities.REGEX_CONDITION, "owned-42", "^owned-[0-9]+$").future.get(5, TimeUnit.SECONDS) == true)
                        System.nanoTime() - started
                    }.sorted()
                    checks.put(JSONObject().put("id", "warm-isolated-binder-condition-latency")
                        .put("samples", JSONArray(latencies)).put("p50Nanos", latencies[31])
                        .put("p95Nanos", latencies[60]).put("p99Nanos", latencies[63])
                        .put("boundary", "caller request to result after service ACK; not system-action latency or a comparative performance claim"))
                    val deadline=RunToken().apply { deadlineNanos=System.nanoTime()+TimeUnit.SECONDS.toNanos(1) }
                    val start=System.nanoTime()
                    // A warmed, exclusively owned worker evaluates bounded pathological input. Its
                    // main looper remains free to enforce the one-shot deadline and exit itself.
                    val work=request(TextCapabilities.REGEX_MATCH,"a".repeat(8192),"a*a*a*a*a*a*a*a*a*b",token=deadline)
                    val outcome=try { work.future.get(8,TimeUnit.SECONDS);error("Pathological evaluation did not hit its deadline") }
                        catch(error: ExecutionException) { requireNotNull(error.cause) }
                    check(outcome is DeadlineExceeded) { "Expected a deadline, observed ${outcome.javaClass.name}: ${outcome.message}" }
                    checks.put(JSONObject().put("id","pathological-regex-deadline").put("elapsedNanos",System.nanoTime()-start))
                } finally {
                    close.invoke(client)
                    check(awaitClosed.invoke(client,5000L)==true) { "Owned worker Binder did not reach actual retirement" }
                }
                checks.put("owned-worker-real-endpoint-death-and-unbind")

                cancellationCheck("owned-provider-production-cancellation", "share-cancellation-") {
                    CapabilityShareCancellationChecks.run(context, directory)
                }
                cancellationCheck("owned-production-share-action-cancellation", "share-action-cancellation-") {
                    CapabilityShareActionCancellationChecks.run(context, directory)
                }

                val resolver=context.contentResolver
                val endpoint=Uri.parse("content://$PACKAGE.share-content")
                val source=File(directory,"source.txt").apply { writeText("仅本任务附件 / 😀\n") }
                val original=source.readBytes()
                repeat(20) { iteration ->
                    val reserved=requireNotNull(resolver.call(endpoint,"reserve",null,Bundle().apply {
                        putString("name","source-$iteration.txt");putString("mime","text/plain")
                    }))
                    val uri=Uri.parse(requireNotNull(reserved.getString("uri")))
                    try {
                        check(runCatching { resolver.openFileDescriptor(uri,"r")?.use {} }.isFailure) { "Uncommitted attachment became readable" }
                        val fd=requireNotNull(resolver.openFileDescriptor(uri,"w"))
                        ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output -> source.inputStream().use { it.copyTo(output) } }
                        check(runCatching { resolver.openFileDescriptor(uri,"w")?.use {} }.isFailure) { "A second writer was admitted" }
                        resolver.call(endpoint,"commit",uri.toString(),null)
                        check(resolver.getType(uri)=="text/plain")
                        resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null)!!.use { row ->
                            check(row.moveToFirst() && row.getString(0)=="source-$iteration.txt" && row.getLong(1)==original.size.toLong())
                        }
                        resolver.openFileDescriptor(uri,"r")!!.let { read ->
                            ParcelFileDescriptor.AutoCloseInputStream(read).use { check(it.readBytes().contentEquals(original)) }
                        }
                        val prepared=resolver.call(endpoint,"prepare",null,Bundle().apply {
                            putStringArrayList("uris",arrayListOf(uri.toString()));putString("text","文本与附件");putString("title","测试分享")
                        })!!
                        @Suppress("DEPRECATION") val pending=requireNotNull(prepared.getParcelable<PendingIntent>("intent"))
                        check(pending.creatorPackage==PACKAGE)
                        pending.cancel() // Verify preparation only; no receiving application is launched.
                    } finally { resolver.call(endpoint,"release",uri.toString(),null) }
                    check(runCatching { resolver.openFileDescriptor(uri,"r")?.use {} }.isFailure)
                    check(source.readBytes().contentEquals(original))
                }
                checks.put("share-reserve-write-commit-metadata-read-release-20-cycles-source-preserved")
            }
            // Record TextView independently before the chooser. A chooser failure used to
            // erase all opportunity to exercise this unrelated production endpoint.
            var editorsPassed = true
            if (stage != "share") {
                val textEdit = CapabilityTextEditChecks.run(runner, directory)
                checks.put(JSONObject().put("id", "owned-textview-production-input-endpoint").put("results", textEdit))
                val virtualTextEdit = CapabilityVirtualTextEditChecks.run(runner, directory)
                checks.put(JSONObject().put("id", "owned-virtual-editor-production-input-endpoint").put("results", virtualTextEdit))
                editorsPassed = textEdit.getBoolean("passed") && virtualTextEdit.getBoolean("passed")
            }
            if (stage != "editors") {
                checks.put(JSONObject().put("id", "cross-uid-chooser-read-grants-and-revocation")
                    .put("results", CapabilityShareGrantChecks.run(runner, directory)))
            }
            check(editorsPassed) { "Editor checks did not all pass; see text-edit.json and virtual-text-edit.json (skipped operations remain unverified)" }
            check(independentFailures.length() == 0) { "Independent cancellation checks failed; see retained per-case evidence" }
            File(directory,"result.json").writeText(JSONObject().put("passed",true).put("checks",checks)
                .put("stage", stage).put("completeOwnedSuite", stage == "full")
                .put("limitations", when (stage) {
                    "share" -> "Only same-user owned chooser cancellation/read grants/revocation; no cross-user sharing or editor/system-effect assertion."
                    "editors" -> "Only owned TextView and Compose 1.12.1 application endpoints; no system target routing, WebView, other Compose contracts or comparative performance. Clipboard-dependent cases remain unverified when skipped."
                    else -> "Owned-process contracts only; no cross-user sharing, system target routing, WebView/other Compose contracts, actual tile or physical screen effect. Clipboard-dependent cases remain unverified when skipped."
                }).toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply { putString("stream","HUKORI_CAPABILITY_BATCH_OWNED passed=${checks.length()} directory=$directory") })
        } catch(error: Throwable) {
            File(directory,"result.json").writeText(JSONObject().put("passed",false).put("checks",checks)
                .put("stage", stage).put("completeOwnedSuite", false)
                .put("failure",error.toString()).put("independentFailures", independentFailures).put("limitations","Partial owned-process checks only; completed independent checks are recorded. Missing cases did not run; skipped clipboard operations remain unverified.").toString(2))
            File(directory,"failure.txt").writeText(error.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply { putString("stream","HUKORI_CAPABILITY_BATCH_OWNED FAILED $directory\n${error.stackTraceToString()}") })
        }
    }
}
