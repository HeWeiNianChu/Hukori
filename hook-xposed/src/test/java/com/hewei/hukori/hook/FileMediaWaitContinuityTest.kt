package com.hewei.hukori.hook

import com.hewei.hukori.model.FileMediaTriggers
import com.hewei.hukori.model.TriggerEvent
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Starts after preparation; real discovery/Hook installation is a separate device gate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class FileMediaWaitContinuityTest {
    private class PreparedSource(val delivered:MutableList<Pair<TriggerEvent,Long>>) : FileMediaPeerSource(
        RuntimeEnvironment.getApplication(),PreparedSource::class.java.classLoader!!,
        { _,_,_ -> error("must reuse already prepared resources") },{ event,revision -> delivered+=event to revision },{ _,_ -> }) {
        var resets=0
        var closed=0
        init {
            val resources=SourceResources().apply { handles+=AutoCloseable { closed++ } }
            FileMediaPeerSource::class.java.getDeclaredField("resources").apply { isAccessible=true }.set(this,resources)
            FileMediaPeerSource::class.java.getDeclaredField("ready").apply { isAccessible=true }.setBoolean(this,true)
        }
        override fun prepare(methods:FileMediaSourceMethods):List<Hook> = error("already prepared")
        override fun reset(){resets++}
        fun capture():Any=requireNotNull(scope)
        fun deliver(token:Any,provider:String,user:Int=0) {
            val values=when(provider) {
                FileMediaTriggers.SCREEN_RECORD -> mapOf("uri" to JsonPrimitive("content://media/external/video/media/42"))
                else -> mapOf("uri" to JsonPrimitive("content://media/external/images/media/42"),
                    "volume" to JsonPrimitive("external"),"mediaId" to JsonPrimitive(42),"mediaType" to JsonPrimitive("IMAGE"),
                    "deletion" to JsonPrimitive("PERMANENT"),"stage" to JsonPrimitive("PUBLISHED"),"published" to JsonPrimitive(true))
            }
            publish(token as Scope,TriggerEvent(provider=provider,userId=user,values=values))
        }
    }
    @Test fun ordinaryPlanAndOtherProviderUpdatesRetainCapturedOwnerAndRevision() {
        val delivered=mutableListOf<Pair<TriggerEvent,Long>>()
        PreparedSource(delivered).use { source ->
            source.update(setOf(FileMediaTriggers.MEDIA_ADDED),0,7)
            val original=source.capture();val resets=source.resets
            source.update(FileMediaTriggers.media,0,8)
            source.deliver(original,FileMediaTriggers.MEDIA_ADDED)
            source.deliver(original,FileMediaTriggers.MEDIA_DELETED)
            val newer=source.capture()
            source.update(setOf(FileMediaTriggers.MEDIA_ADDED),0,9)
            source.deliver(newer,FileMediaTriggers.MEDIA_ADDED)
            source.deliver(newer,FileMediaTriggers.MEDIA_DELETED)
            source.deliver(source.capture(),FileMediaTriggers.MEDIA_ADDED)
            assertEquals(listOf(7L,8L,9L),delivered.map { it.second })
            assertEquals(resets,source.resets);assertEquals(0,source.closed)
        }
    }
    @Test fun removedReaddedProvidersUsersAndRetirementRejectEarlierCaptures() {
        val delivered=mutableListOf<Pair<TriggerEvent,Long>>()
        val source=PreparedSource(delivered)
        source.update(FileMediaTriggers.media,0,1);val first=source.capture()
        source.update(setOf(FileMediaTriggers.MEDIA_ADDED),0,2)
        source.update(FileMediaTriggers.media,0,3)
        source.deliver(first,FileMediaTriggers.MEDIA_DELETED)
        source.deliver(first,FileMediaTriggers.MEDIA_ADDED)
        source.update(FileMediaTriggers.media,10,4)
        source.deliver(first,FileMediaTriggers.MEDIA_ADDED)
        val current=source.capture();source.close()
        source.deliver(current,FileMediaTriggers.MEDIA_ADDED,10)
        assertEquals(listOf(1L),delivered.map { it.second })
        assertEquals(1,source.closed)
    }
}
