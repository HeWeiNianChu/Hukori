package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test
import java.io.*
import kotlinx.serialization.json.JsonPrimitive

class GestureDataTest {
    private val geometry=GestureGeometry(1080,2400,0)
    private val a=GesturePointer(3,1);private val b=GesturePointer(9,2)
    private fun motion(action:Int,t:Long,points:List<GesturePointer> = listOf(a),history:List<Long> = emptyList()) =
        GestureMotion(action,0,points,(history+t).map { time -> GestureSample(time,points.map{GestureCoords(30f+time,100f,0.5f,0.2f,3f,2f,4f,3f,0.1f,0.2f)}) })
    private fun packets()=listOf(GesturePacket.Geometry(geometry),GesturePacket.Motion(motion(0,0)),
        GesturePacket.Motion(motion(5 or (1 shl 8),4,listOf(a,b))),
        GesturePacket.Motion(motion(2,10,listOf(a,b),listOf(6,8))),
        GesturePacket.Motion(motion(6 or (1 shl 8),11,listOf(a,b))),GesturePacket.Motion(motion(1,13)),GesturePacket.End("STOPPED",false))
    private fun bytes(p:List<GesturePacket>):ByteArray=ByteArrayOutputStream().also { b->GestureCodec.Writer(b).use{w->p.forEach(w::append)} }.toByteArray()
    @Test fun portableRoundtripPreservesMultitouchIdsHistoryAndAxes() {
        val p=packets();val b=bytes(p);val restored=mutableListOf<GesturePacket>()
        GestureCodec.Reader(ByteArrayInputStream(b)).use { r->while(true)restored+=r.next() ?: break }
        assertEquals(p,restored)
        val s=GestureCodec.validate(ByteArrayInputStream(b));assertEquals(7,s.samples);assertEquals(5,s.events);assertEquals(13L,s.durationMs)
    }
    @Test fun incompleteAndInvalidStreamsNeverPassPreflight() {
        val b=bytes(packets());for(size in listOf(0,3,b.size-1))assertThrows(Exception::class.java){GestureCodec.validate(ByteArrayInputStream(b.copyOf(size)))}
        assertThrows(Exception::class.java){GestureCodec.validate(ByteArrayInputStream(bytes(packets().dropLast(1))))}
        assertThrows(Exception::class.java){GestureCodec.validate(ByteArrayInputStream(bytes(listOf(GesturePacket.Geometry(geometry),GesturePacket.Motion(motion(1,0)),GesturePacket.End("X",false)))))}
        assertThrows(Exception::class.java){GestureCodec.validate(ByteArrayInputStream(bytes(packets()+GesturePacket.Geometry(geometry))))}
    }
    @Test fun lengthPrefixCannotAllocateAnUnboundedPacket() {
        val header=byteArrayOf(72,75,71,1,-1,-1,-1,127)
        assertThrows(Exception::class.java){GestureCodec.Reader(ByteArrayInputStream(header)).next()}
    }
    @Test fun segmentsRequireTouchReleaseAndNewCompleteDown() {
        val rotated=GestureGeometry(2400,1080,1)
        val p=listOf(GesturePacket.Geometry(geometry),GesturePacket.Motion(motion(0,0)),GesturePacket.Motion(motion(3,2)),
            GesturePacket.Geometry(rotated),GesturePacket.Motion(motion(0,4).copy(downMs=4)),GesturePacket.Motion(motion(1,8).copy(downMs=4)),GesturePacket.End("TIME_LIMIT",true))
        assertEquals(2,GestureCodec.validate(ByteArrayInputStream(bytes(p))).segments)
        assertThrows(Exception::class.java){GestureCodec.validate(ByteArrayInputStream(bytes(p.filterIndexed { index,_->index!=2 })))}
    }
    @Test fun liftedPointersAreNotReintroducedByCancel() {
        val after=motion(6 or (1 shl 8),11,listOf(a,b)).activeAfter()!!
        assertEquals(listOf(a),after.pointers);assertEquals(1,after.cancel().samples.last().coords.size)
        assertNull(motion(1,12).activeAfter())
    }
    @Test fun speedUsesSameAbsoluteMappingForDownAndHistory() {
        assertEquals(100L,GestureTransform.time(200,2.0));assertEquals(50L,GestureTransform.time(100,2.0))
        assertEquals(6_000_000L,GestureTransform.time(600_000,0.1))
        assertThrows(Exception::class.java){GestureTransform.time(1,Double.NaN)}
    }
    @Test fun geometryAdaptationIsExplicit() {
        val m=motion(0,0);val target=GestureGeometry(2400,1080,1)
        assertThrows(Exception::class.java){GestureTransform.motion(m,geometry,target,GestureFit.ORIGINAL)}
        val scaled=GestureTransform.motion(m,geometry,target,GestureFit.SCALE).samples.single().coords.single()
        assertEquals(30f/1080*2400,scaled.x,0.001f)
        val rotated=GestureTransform.motion(m,geometry,target,GestureFit.ROTATE_SCALE).samples.single().coords.single()
        assertEquals(100f,rotated.x,0.001f);assertEquals(1050f,rotated.y,0.001f)
    }
    @Test fun allFiveCatalogAndConfigurationContractsArePresent() {
        assertEquals(5,GestureCapabilities.definitions.size)
        GestureCapabilities.definitions.forEach { d->assertEquals(d.kind==CapabilityKind.CONDITION,d.script!!.provider==GestureCapabilities.RECORDING) }
        val n=ScriptNode(provider=GestureCapabilities.PLAY,configuration=mapOf("gestureId" to JsonPrimitive("{gestureResult.gestureId}")))
        GestureCapabilities.parse(n,deferred=true)
        assertThrows(Exception::class.java){GestureCapabilities.parse(n)}
        assertThrows(Exception::class.java){GestureCapabilities.parse(n.copy(configuration=mapOf("gestureId" to JsonPrimitive("id"),"speed" to JsonPrimitive("NaN"))))}
    }
    @Test fun nativeAndComponentGesturesRequireTheAppendedRuntimeContract() {
        assertTrue(GestureCapabilities.MIN_RUNTIME_VERSION > 57)
        GestureCapabilities.definitions.forEach { definition ->
            listOf(requireNotNull(definition.script), ScriptNode(component = CapabilityRef(definition.id, definition.version))).forEach { node ->
                val rule = if (definition.kind == CapabilityKind.CONDITION)
                    RuleDefinition(hook = null, conditions = listOf(node))
                else RuleDefinition(hook = null, actions = listOf(node))
                assertEquals(definition.name, GestureCapabilities.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(rule)) { definition })
            }
        }
    }

}
