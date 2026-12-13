package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.model.ApplicationTriggers as A
import com.hewei.hukori.model.PrivacyUsage
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ApplicationSourceContractsTest {
    private fun method(group:String,role:String)=ApplicationSourceContracts.groups.getValue(group).methods.single {it.role==role}
    @Test fun mixedVendorLayoutsAreChosenPerMemberRatherThanPerSdk() {
        val stop=method(A.ACTIVITY,"activityStopped")
        assertEquals(3,stop.select { it.parameters.size==3 }.parameters.size)
        assertEquals(2,method(A.PLAYBACK,"handleStateEvent").select { it.parameters.last()=="int" }.parameters.size)
        assertEquals(listOf("int"),method(A.AUDIO_FOCUS,"dispatchFocusChange").select {it.parameters.size==1}.parameters)
        assertEquals(10,method(A.AUDIO_FOCUS,"requestAudioFocus").select {it.parameters.size==10}.parameters.size)
        assertEquals("com.android.server.wm.Task\$ActivityState",method(A.ACTIVITY,"setState").select {it.parameters.first().contains("Task$")}.parameters.first())
        assertEquals(7,method(A.NOTIFICATION,"cancelNotificationLocked").select {it.parameters.size==7}.parameters.size)
    }
    @Test fun knownDelegationChoosesFinalMethodAndOtherAmbiguityIsRejected() {
        assertEquals(4,method(A.TASK,"notifyTaskRemoved").select {true}.parameters.size)
        assertEquals("postNotification",method(A.NOTIFICATION,"post").select {true}.name)
        assertEquals("run",method(A.NOTIFICATION,"post").select {it.name=="run"}.name)
        assertThrows(IllegalStateException::class.java) {method(A.ACTIVITY,"activityStopped").select {true}}
        assertThrows(IllegalStateException::class.java) {method(A.PROCESS,"handleProcessStartedLocked").select {false}}
    }
    @Test fun privacySeparatesClassMigrationFromDeviceAttributionMigration() {
        val old=PrivacyHookProfile.methods("com.android.server.appop.AppOpsService\$AttributedOp",false)
        val migrated=PrivacyHookProfile.methods("com.android.server.appop.AttributedOp",false)
        val devices=PrivacyHookProfile.methods("com.android.server.appop.AttributedOp",true)
        assertEquals(old.map {it.parameters},migrated.map {it.parameters})
        assertEquals(10,migrated.first().parameters.size);assertEquals(12,devices.first().parameters.size)
    }
    @Test fun exportProductionContractsForRawDexAndNativeSampleVerification() {
        fun SystemMethodDescriptor.json()=buildJsonObject {
            put("owner",owner);put("name",name);put("result",result);put("parameters",JsonArray(parameters.map(::JsonPrimitive)))
        }
        fun ApplicationSourceContracts.Field.json()=buildJsonObject {
            put("owner",owner);put("name",name);put("role",role);put("types",JsonArray(types.map(::JsonPrimitive)))
        }
        fun ApplicationSourceContracts.Group.json():JsonObject=buildJsonObject {
            put("layout",layout)
            put("methods",JsonArray(methods.map { method ->buildJsonObject {
                put("role",method.role);put("delegated",method.delegated);put("variants",JsonArray(method.variants.map {it.json()}))
            }}))
            put("fields",JsonArray(fields.map {it.json()}))
            put("absentMethods",JsonArray(absentMethods.map {it.json()}))
            put("absentFields",JsonArray(absentFields.map {it.json()}))
            put("alternatives",JsonArray(alternatives.map {it.json()}))
        }
        val catalog=buildJsonObject {
            put("groups",buildJsonObject {
                ApplicationSourceContracts.groups.forEach { (id,group) -> put(id,group.json()) }
            })
            put("dependencies",buildJsonObject {
                put("system.broadcast",buildJsonObject {
                    put("methods",buildJsonArray {add(buildJsonObject {
                        put("role","acceptedBroadcast");put("delegated",false)
                        put("variants",JsonArray(SystemSourceContracts.broadcasts.map {it.method.json()}))
                    })})
                    put("fields",JsonArray(emptyList()))
                })
                put("system.boot",ApplicationSourceContracts.Group(listOf(ApplicationSourceContracts.Method("bootPhase",SystemSourceContracts.bootPhases)),
                    listOf(ApplicationSourceContracts.Field("com.android.server.SystemServiceManager","mContext",listOf("android.content.Context")))).json())
            })
            put("privacy",JsonArray(PrivacyHookProfile.layouts.map { it.contract().json() }))
            put("packageQueues",JsonArray(PackageBroadcastContracts.routes.map {route ->buildJsonObject {
                put("owner",route.owner);put("methods",JsonArray(route.methods.map {it.json()}))
            }}))
            put("packageQueueFields",JsonArray(PackageBroadcastContracts.fields.map {it.json()}))
            put("operations",JsonObject(PrivacyUsage.operationNames.mapValues {JsonPrimitive(it.value)}))
            put("labels",buildJsonObject {A.ids.forEach {put(it,A.title(it))}})
        }
        assertEquals(8,ApplicationSourceContracts.groups.size)
        File("build/reports/application-event-contracts.json").apply {requireNotNull(parentFile).mkdirs();writeText(catalog.toString())}
    }
}
