package com.hewei.hukori.store

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class LegacySettingsTest {
    @Test fun oldThemeAndImplicitGroupsSurviveMigration() {
        val snapshot=RuleSnapshot(rules=listOf(Samples.command().copy(group="常用"),Samples.screen().copy(group="常用")))
        val settings=LegacySettings.materialize(snapshot,mapOf("appearance" to "Dark"))
        assertEquals("DARK",Wire.json.decodeFromString<AppearancePreferences>(settings.getValue("appearance")).themeMode)
        val groups=Wire.json.decodeFromString<List<CommandCollection>>(settings.getValue("collections"))
        assertEquals(setOf("常用" to true,"常用" to false),groups.map { it.name to it.command }.toSet())
    }
    @Test fun explicitGroupIdentityAndEmptyGroupsArePreserved() {
        val groups=listOf(CommandCollection(id="stable",name="常用",command=true),CommandCollection(id="empty",name="空集合",command=true))
        val settings=LegacySettings.materialize(RuleSnapshot(rules=listOf(Samples.command().copy(group="常用"))),mapOf("collections_v1" to Wire.json.encodeToString(groups)))
        assertEquals(groups,Wire.json.decodeFromString<List<CommandCollection>>(settings.getValue("collections")))
    }
}
