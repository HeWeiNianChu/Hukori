package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Test
import java.util.concurrent.*

/** Runs production actions and script facades; records committed events, including negative cases. */
class VariableEntryPathsTest {
    @Test fun productionVariableWritesPublishOrderedEventsAndKeepFeedback() {
        val host = LocalRuntimeHost(null, ShellExecutor("/bin/sh"))
        val rows = LinkedBlockingQueue<VariableOccurrence>()
        val finished = LinkedBlockingQueue<ExecutionRecord>()
        val registry = host.variables
        fun native(op: String, vararg fields: Pair<String, JsonElement>) = ScriptNode(provider = "variable.global.$op",
            configuration = mapOf("name" to JsonPrimitive("native"), *fields))
        val rule = RuleDefinition(hook = null, actions = listOf(
            native("create", "type" to JsonPrimitive("Int"), "hasValue" to JsonPrimitive(true), "value" to JsonPrimitive("1")),
            native("update", "operation" to JsonPrimitive("Plus1")),
            native("set", "value" to JsonPrimitive("2")),
            native("clear"), native("delete"),
            ScriptNode(source = "hukori.createGlobalVar('script','Int',3n); hukori.setGlobalVar('script',3n); hukori.updateGlobalVar('script','Plus1'); hukori.clearGlobalVar('script'); hukori.deleteGlobalVar('script'); true;"),
            ScriptNode(language = Language.MVEL, source = "hukori.createGlobalVar('mvel','String','before'); hukori.setGlobalVar('mvel','after'); hukori.deleteGlobalVar('mvel'); true;"),
            ScriptNode(source = "shortx.writeGlobalVar('legacy','before'); shortx.writeGlobalVar('legacy','after'); hukori.deleteGlobalVar('legacy'); true;"),
            ScriptNode(source = "hukori.createGlobalVar('dictionary','Dictionary',{}); hukori.setGlobalDictionaryValue('dictionary','key',1n); hukori.setGlobalDictionaryValue('dictionary','key',1n); hukori.removeGlobalDictionaryValue('dictionary','key'); hukori.deleteGlobalVar('dictionary'); hukori.createCommandParam('private','String','local'); true;")))
        val engine = RuleEngine("owned-variable-entries", host = host,
            changed = { if (it.status != RunStatus.RUNNING) finished.add(it) })
        try {
            registry.occurrences.subscribe(rows::add).use {
                engine.prepareRule(rule); engine.run(rule)
                val result = requireNotNull(finished.poll(20, TimeUnit.SECONDS)) { "variable entrypoints timed out" }
                check(result.status == RunStatus.SUCCESS) { result.error.orEmpty() }
                registry.create(registry.global, "sentinel", VariableKind.STRING, "done")
                val expected = listOf("native", "script").flatMap { name ->
                    listOf("ADD", "UPDATE", "UPDATE", "DELETE").map { name to it }
                } + listOf("mvel", "legacy").flatMap { name -> listOf("ADD", "UPDATE", "DELETE").map { name to it } } +
                    listOf("ADD", "UPDATE", "UPDATE", "DELETE").map { "dictionary" to it } + ("sentinel" to "ADD")
                val actual = List(expected.size) { requireNotNull(rows.poll(5, TimeUnit.SECONDS)) { "missing variable event $it" } }
                check(actual.map { it.values.getValue("name").jsonPrimitive.content to it.values.getValue("operation").jsonPrimitive.content } == expected)
                check(actual.zipWithNext().all { it.first.revision < it.second.revision } && rows.poll() == null)
                check(actual.dropLast(1).all { it.feedback === actual.first().feedback }) { "write entry lost feedback identity" }
                check(actual[2].values["newValueStatus"] == JsonPrimitive("UNSET"))
            }
        } finally {
            engine.close(); val retired = engine.awaitClosed(5000); host.close()
            check(registry.awaitClosed(5000) && retired)
        }
    }

}
