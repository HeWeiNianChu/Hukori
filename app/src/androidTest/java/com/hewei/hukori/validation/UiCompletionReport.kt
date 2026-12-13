package com.hewei.hukori.validation

import org.json.JSONObject
import java.io.File

/** Keeps only the current mutable case in memory; completed cases live on disk. */
internal class UiCompletionReport(private val directory: File) {
    private val completed = File(directory, "completed-cases.jsonl")
    private var current: JSONObject? = null
    private var count = 0

    init {
        check(!completed.exists()) { "A UI report must own a new evidence directory" }
    }

    @Synchronized
    fun put(value: JSONObject) {
        current?.let { previous ->
            completed.appendText(previous.toString() + "\n")
        }
        current = value
        count++
    }

    @Synchronized
    fun length(): Int = count

    @Synchronized
    fun getJSONObject(index: Int): JSONObject {
        // Existing assertions inspect or enrich only the most recently recorded case.
        require(index == count - 1) { "Completed UI cases are immutable" }
        return checkNotNull(current)
    }

    @Synchronized
    fun writeResult(metadata: JSONObject = JSONObject()) {
        require(!metadata.has("cases"))
        val temporary = File(directory, "result.json.tmp")
        temporary.bufferedWriter().use { output ->
            output.write("{\"cases\":[\n")
            var first = true
            fun writeCase(value: String) {
                if (!first) output.write(",\n")
                output.write(value)
                first = false
            }
            if (completed.exists()) {
                completed.bufferedReader().useLines { lines -> lines.forEach(::writeCase) }
            }
            current?.let { writeCase(it.toString()) }
            output.write("\n]")
            if (metadata.length() > 0) {
                val suffix = metadata.toString()
                output.write(",")
                output.write(suffix, 1, suffix.length - 2)
            }
            output.write("}\n")
        }
        check(temporary.renameTo(File(directory, "result.json"))) {
            "Could not publish UI evidence; previous result and temporary file preserved"
        }
    }
}
