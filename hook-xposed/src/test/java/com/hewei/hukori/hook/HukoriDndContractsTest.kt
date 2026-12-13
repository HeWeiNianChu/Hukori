package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class HukoriDndContractsTest {
    class Uri
    open class Reader {var value=0;var reads=0;fun getZenMode():Int {reads++;return value}}
    open class Legacy:Reader() {
        var writes=0;var fail=false
        fun setZenMode(mode:Int,uri:Uri?,reason:String) {
            assertNull(uri);assertEquals("Hukori:automation",reason);writes++;value=mode
            if(fail)error("submitted-unknown")
        }
    }
    class Modern:Legacy() {
        var modern=0
        fun setZenMode(mode:Int,uri:Uri?,reason:String,fromUser:Boolean) {assertFalse(fromUser);modern++;super.setZenMode(mode,uri,reason)}
    }
    class Writer {var writes=0;fun setZenMode(mode:Int,uri:Uri?,reason:String) {writes++}}
    class Wrong:Reader() {var writes=0;fun setZenMode(mode:Int,uri:Uri?,reason:String):Boolean {writes++;return true}}
    private fun methods(target:Any)=HukoriDndMethods(HukoriCallTarget(target,target.javaClass),Uri::class.java)
    private fun plan(provider:String,vararg values:Pair<String,String>)=SystemControls.parse(ScriptNode(provider=provider,configuration=values.associate {it.first to JsonPrimitive(it.second)}))
    @Test fun readOnlyAndWriteOnlyRemainIndependentAndUnknownIsNotFalse() {
        val reader=Reader();val control=DndControls(methods(reader));val match=plan(SystemControls.DND_MATCH,"mode" to "PRIORITY")
        assertFalse(control.matches(match,control.read(match,RunToken())))
        for(mode in 0..3) {reader.value=mode;assertEquals(mode,control.read(match,RunToken()))}
        reader.value=4;assertThrows(CapabilityUnavailable::class.java) {control.read(match,RunToken())}
        val writer=Writer();DndControls(methods(writer)).execute(plan(SystemControls.DND,"mode" to "ALARMS"),RunToken());assertEquals(1,writer.writes)
    }
    @Test fun modernAndLegacyParametersKeepGlobalZenAndUnknownWriteIsNotReplayed() {
        val modern=Modern();val control=DndControls(methods(modern))
        control.execute(plan(SystemControls.DND,"mode" to "PRIORITY"),RunToken());assertEquals(0,modern.reads);assertEquals(1,modern.modern)
        control.execute(plan(SystemControls.DND,"mode" to "TOGGLE"),RunToken());assertEquals(0,modern.value);assertEquals(1,modern.reads)
        modern.fail=true
        assertEquals("submitted-unknown",assertThrows(IllegalStateException::class.java) {control.execute(plan(SystemControls.DND,"mode" to "NONE"),RunToken())}.message)
        assertEquals(3,modern.writes)
        val legacy=Legacy();DndControls(methods(legacy)).execute(plan(SystemControls.DND,"mode" to "NONE"),RunToken());assertEquals(2,legacy.value)
    }
    @Test fun cancellationAndWrongReturnFailBeforeAnyWrite() {
        val legacy=Legacy();val token=RunToken().apply {cancelled=true}
        assertThrows(java.util.concurrent.CancellationException::class.java) {DndControls(methods(legacy)).execute(plan(SystemControls.DND),token)}
        assertEquals(0,legacy.writes)
        val wrong=Wrong();val controls=DndControls(methods(wrong))
        assertEquals(0,controls.read(plan(SystemControls.DND_MATCH),RunToken()))
        assertThrows(CapabilityUnavailable::class.java) {controls.execute(plan(SystemControls.DND,"mode" to "TOGGLE"),RunToken())}
        assertEquals(0,wrong.writes);assertEquals(1,wrong.reads)
    }
}
