package com.hewei.hukori.hook

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Export the production contracts, including caller edges, for the actual sample scanner. */
class HukoriWakefulnessQueryExportTest {
    @Test fun exportProductionWakefulnessContracts() {
        val groups = HukoriWakefulnessProfile.entries.associate { profile ->
            profile.name to JsonArray(HukoriWakefulnessContracts.queries(profile).map { q -> buildJsonObject {
                put("id", q.id); put("owner", q.declaringClass); put("name", q.name); put("result", q.returnType)
                put("parameters", JsonArray(q.parameters.map { JsonArray(it.map(::JsonPrimitive)) }))
                put("strings", JsonArray(q.strings.map(::JsonPrimitive)))
                put("nested", q.nestedClass); put("revision", q.revision); put("namePrefix", q.namePrefix)
                put("invokes", JsonArray(q.invokes.map { call -> buildJsonObject {
                    put("owner", call.owner); put("name", call.name); put("result", call.result)
                    put("parameters", JsonArray(call.parameters.map(::JsonPrimitive)))
                } }))
            } })
        }
        assertEquals(listOf(2, 2, 1), groups.values.map { it.size })
        File("build/reports/screen-wakefulness-queries.json").apply {
            parentFile?.mkdirs(); writeText(Json { prettyPrint = true }.encodeToString(JsonObject(groups)) + "\n")
        }
    }
}
