package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodQuery
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Export the actual production queries for native sample verification; no copied matchers. */
class HukoriCapabilityQueryExportTest {
    @Test fun exportProductionQueriesForOfflineNativeProbe() {
        fun query(q: SystemMethodQuery) = buildJsonObject {
            put("id", q.id); put("owner", q.declaringClass); put("name", q.name); put("result", q.returnType)
            put("parameters", JsonArray(q.parameters.map { JsonArray(it.map(::JsonPrimitive)) }))
            put("strings", JsonArray(q.strings.map(::JsonPrimitive)))
            put("nested", q.nestedClass); put("revision", q.revision); put("namePrefix", q.namePrefix)
            put("invokes", JsonArray(q.invokes.map { call -> buildJsonObject {
                put("owner", call.owner); put("name", call.name); put("result", call.result)
                put("parameters", JsonArray(call.parameters.map(::JsonPrimitive)))
            } }))
        }
        val groups = mapOf("sms" to HukoriSmsProviderContracts.queries, "xiaomiFocus" to HukoriXiaomiFocusContracts.queries, "smsLimits" to HukoriSmsProviderContracts.limitQueries) + HukoriFloatingReply.Profile.entries.associate {
            it.name to HukoriFloatingReply.queries(it)
        }
        assertEquals(5, groups.size)
        assertTrue(groups.values.all { list -> list.map { it.id }.distinct().size == list.size })
        File("build/reports/notification-sms-queries.json").apply {
            parentFile.mkdirs()
            writeText(Json { prettyPrint = true }.encodeToString(JsonObject(groups.mapValues { JsonArray(it.value.map(::query)) })) + "\n")
        }
    }
}
