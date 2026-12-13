package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.util.JsonReader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Exercises report persistence without creating an Activity or executing a capability. */
internal object UiCompletionReportCheck {
    fun run(runner: Instrumentation) {
        val directory = File(runner.targetContext.getExternalFilesDir(null),
            "ui-completion-report-storage-${System.currentTimeMillis()}").apply { mkdirs() }
        runner.sendStatus(0, Bundle().apply { putString("directory", directory.absolutePath) })
        val cases = JSONArray()
        var failure: Throwable? = null
        try {
            val storage = File(directory, "owned-storage-check").apply { mkdirs() }
            val report = UiCompletionReport(storage)
            report.writeResult(JSONObject().put("complete", false))
            check(JSONObject(File(storage, "result.json").readText()).getJSONArray("cases").length() == 0)
            val payload = "界面 / \"quoted\" \\ newline\n" + "x".repeat(24 * 1024)
            report.put(JSONObject().put("index", 0).put("payload", payload))
            report.writeResult()
            report.getJSONObject(0).put("late", "updated after checkpoint")
            report.writeResult()
            val first = JSONObject(File(storage, "result.json").readText()).getJSONArray("cases")
            check(first.length() == 1 && first.getJSONObject(0).getString("late") == "updated after checkpoint")
            val count = 3_000
            for (index in 1 until count) report.put(JSONObject().put("index", index).put("payload", payload))
            check(report.length() == count)
            val metadata = JSONObject().put("complete", false).put("cleanupCompleted", false)
                .put("captureFailure", JSONObject().put("reason", "owned storage regression"))
            report.writeResult(metadata)
            report.writeResult(metadata)
            val output = File(storage, "result.json")
            check(output.length() > 64L * 1024 * 1024)
            var observed = 0
            JsonReader(output.bufferedReader()).use { reader ->
                reader.beginObject()
                check(reader.nextName() == "cases")
                reader.beginArray()
                while (reader.hasNext()) {
                    reader.beginObject()
                    var index = -1
                    var text: String? = null
                    var late: String? = null
                    while (reader.hasNext()) when (reader.nextName()) {
                        "index" -> index = reader.nextInt()
                        "payload" -> text = reader.nextString()
                        "late" -> late = reader.nextString()
                        else -> error("Unexpected field in persisted case")
                    }
                    reader.endObject()
                    check(index == observed && text == payload)
                    check(late == if (observed == 0) "updated after checkpoint" else null)
                    observed++
                }
                reader.endArray()
                check(reader.nextName() == "complete" && !reader.nextBoolean())
                check(reader.nextName() == "cleanupCompleted" && !reader.nextBoolean())
                check(reader.nextName() == "captureFailure")
                reader.beginObject()
                check(reader.nextName() == "reason" && reader.nextString() == "owned storage regression")
                reader.endObject()
                check(!reader.hasNext())
                reader.endObject()
            }
            check(observed == count)
            val digest = MessageDigest.getInstance("SHA-256")
            output.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    digest.update(buffer, 0, size)
                }
            }
            val bytes = output.length()
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            check(output.delete())
            check(File(storage, "completed-cases.jsonl").delete())
            check(storage.delete())
            cases.put(JSONObject().put("id", "bounded-report-storage").put("records", count)
                .put("bytesVerified", bytes).put("sha256", hash).put("ownedStressFilesRemoved", true)
                .put("status", "empty / mutable tail / repeat publication / full ordered streaming read passed"))
        } catch (error: Throwable) {
            failure = error
            File(directory, "failure.txt").writeText(error.stackTraceToString())
        }
        File(directory, "result.json").writeText(JSONObject().put("cases", cases)
            .put("complete", failure == null).toString(2))
        runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply {
                putString("stream", if (failure == null) "HUKORI_UI_COMPLETION cases=${cases.length()} dir=$directory\n"
                    else "HUKORI_UI_COMPLETION FAIL ${failure.message} dir=$directory\n")
            })
    }
}
