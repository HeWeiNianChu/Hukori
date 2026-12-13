package com.hewei.hukori.store

import com.hewei.hukori.model.*

/** Reconstruct derived legacy settings before committing a migration, including implicit groups. */
object LegacySettings {
    fun materialize(snapshot:RuleSnapshot?, saved:Map<String,String>):Map<String,String> = buildMap {
        snapshot?.runtime?.let { put("runtime",Wire.json.encodeToString(it)) }
        val appearance=saved["appearance_v2"]?.let { Wire.json.decodeFromString<AppearancePreferences>(it) }
            ?: saved["appearance"]?.let { AppearancePreferences(themeMode=when(it){"Light"->"LIGHT";"Dark"->"DARK";"System"->"SYSTEM";else->"MONET_SYSTEM"}) }
        appearance?.let { put("appearance",Wire.json.encodeToString(it.normalized())) }
        for(name in listOf("layout:direct","layout:auto")) saved[name]?.let {
            put(name,Wire.json.encodeToString(Wire.json.decodeFromString<ListPreferences>(it)))
        }
        val collections=saved["collections_v1"]?.let { Wire.json.decodeFromString<List<CommandCollection>>(it) }.orEmpty()
        val implicit=snapshot?.rules.orEmpty().filter { it.group.isNotBlank() }.map { it.group to (it.hook==null) }.distinct()
            .filter { (name,command)->collections.none { it.name==name && it.command==command } }
            .map { (name,command)->CommandCollection(name=name,command=command) }
        put("collections",Wire.json.encodeToString(collections+implicit))
    }
}
