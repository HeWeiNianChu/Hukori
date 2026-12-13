package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery

internal object HukoriWakefulnessContracts {
    const val POWER = "com.android.server.power.PowerManagerService"
    private const val GROUP = "com.android.server.power.PowerGroup"
    private const val MAPPER = "com.android.server.power.DisplayGroupPowerStateMapper"
    val group = SystemMethodQuery("screen.awake.group-commit/1", "$POWER\$PowerGroupWakefulnessChangeListener",
        "onWakefulnessChangedLocked", "void", listOf(listOf("int", "int", "long", "int", "int", "int", "java.lang.String", "java.lang.String")))
    val groupCaller = SystemMethodQuery("screen.awake.group-caller/1", GROUP, "setWakefulnessLocked", "boolean",
        listOf(listOf("int", "long", "int", "int", "int", "java.lang.String", "java.lang.String")),
        invokes = listOf(SystemMethodDescriptor("$GROUP\$PowerGroupListener", "onWakefulnessChangedLocked", group.parameters.single(), "void")))
    val mapper = SystemMethodQuery("screen.awake.mapper-commit/1", MAPPER, "setWakefulnessLocked", "boolean", listOf(listOf("int", "int")))
    val mapperCaller = SystemMethodQuery("screen.awake.mapper-caller/1", POWER, "setWakefulnessLocked", "void",
        group.parameters, invokes = listOf(SystemMethodDescriptor(MAPPER, mapper.name, mapper.parameters.single(), "boolean")))
    val single = SystemMethodQuery("screen.awake.single-commit/1", POWER, "setWakefulnessLocked", "void", listOf(listOf("int", "int", "long")))
    fun queries(profile: HukoriWakefulnessProfile) = when (profile) {
        HukoriWakefulnessProfile.GROUP -> listOf(group, groupCaller)
        HukoriWakefulnessProfile.MAPPER -> listOf(mapper, mapperCaller)
        HukoriWakefulnessProfile.SINGLE -> listOf(single)
    }
}

/** Bounded source state. New commits/topology events always win over an in-flight initial read. */
internal class HukoriInteractiveState(private val publish: (Boolean?) -> Unit) {
    private var open = true
    private var group: Int? = null
    private var revision = 0L
    private var value: Boolean? = null
    @Synchronized fun ticket() = revision
    @Synchronized fun snapshot() = value
    @Synchronized fun mapped(ticket: Long, nextGroup: Int?, interactive: Boolean?): Boolean {
        if (!open || ticket != revision) return false
        group = nextGroup; value = interactive; publish(interactive); return true
    }
    @Synchronized fun committed(id: Int, interactive: Boolean?) {
        if (!open) return
        // Before the first mapping, an event still invalidates any concurrent baseline read.
        if (group != null && group != id) return
        revision++
        if (group != null && value != interactive) { value = interactive; publish(interactive) }
    }
    @Synchronized fun invalidate() {
        if (!open) return
        revision++; group = null; value = null; publish(null)
    }
    @Synchronized fun close() { open = false; revision++; group = null; value = null }
}
