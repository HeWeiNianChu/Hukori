package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ScreenSourceContractsTest {
    @Test fun fullNodeAndWindowSignaturesRejectUnknownAndAmbiguousLayouts() {
        fun select(layouts:List<List<String>>) = ScreenSourceContracts.selectLayout(layouts.map {
            SystemMethodDescriptor(ScreenSourceContracts.connection,"findAccessibilityNodeInfoByAccessibilityId",it,"void")
        },ScreenSourceContracts.connection,"findAccessibilityNodeInfoByAccessibilityId","void",ScreenSourceContracts.findLayouts)
        assertEquals(9,select(listOf(ScreenSourceContracts.legacyFind)).parameters.size)
        assertEquals(10,select(listOf(ScreenSourceContracts.matrixFind)).parameters.size)
        assertThrows(IllegalStateException::class.java){select(ScreenSourceContracts.findLayouts)}
        assertThrows(IllegalStateException::class.java){select(listOf(ScreenSourceContracts.legacyFind.dropLast(1)+"int"))}
        assertEquals(listOf(listOf("int"),listOf("int","boolean")),ScreenSourceContracts.trackingLayouts)
    }
    @Test fun equalRefreshKeepsPendingEventsButUserConfigAndRestartInvalidate() {
        val source=ScreenSourceEpoch();val callback:()->Unit={}
        val initial=source.configure(0,listOf("package"),callback)
        assertEquals(initial,source.configure(0,listOf("package"),callback))
        assertTrue(source.configure(0,listOf("other"),callback)>initial)
        val current=source.get();assertTrue(source.configure(10,listOf("other"),callback)>current)
        val old=source.get();source.incrementAndGet();assertTrue(source.get()>old)
        source.configure(10,emptyList<String>(),callback);val off=source.get()
        assertTrue(source.configure(10,listOf("other"),callback)>off)
    }
    @Test fun windowSignalDoesNotLoseEventBetweenSnapshotAndWaiting() {
        val signal=ScreenWindowSignal();val first=signal.next();assertSame(first,signal.next())
        signal.signal();assertTrue(first.isDone);assertFalse(signal.next().isDone)
        val second=signal.next();first.cancel(false);signal.signal();assertTrue(second.isDone)
    }
    @Test fun exportActualProductionHooksForNativeSampleChecks() {
        val profiles = listOf(false,true).flatMap { legacy -> listOf(false,true).map { delegated ->
        val queries=ScreenSourceContracts.hooks(legacy,delegated).values.map {q ->buildJsonObject {
            put("id",q.id);put("owner",q.declaringClass);put("name",q.name);put("result",q.returnType)
            put("parameters",JsonArray(q.parameters.map{JsonArray(it.map(::JsonPrimitive))}))
            put("strings",JsonArray(q.strings.map(::JsonPrimitive)));put("nested",q.nestedClass);put("namePrefix",q.namePrefix)
            put("invokes",JsonArray(q.invokes.map {m->buildJsonObject {
                put("owner",m.owner);put("name",m.name);put("result",m.result);put("parameters",JsonArray(m.parameters.map(::JsonPrimitive)))
            }}))
        }}
        assertEquals(6,queries.size)
        buildJsonObject { put("legacy",legacy);put("delegatedEvents",delegated);put("queries",JsonArray(queries)) }
        } }
        File("build/reports/screen-content-contracts.json").apply{parentFile.mkdirs();writeText(JsonArray(profiles).toString())}
    }
}
