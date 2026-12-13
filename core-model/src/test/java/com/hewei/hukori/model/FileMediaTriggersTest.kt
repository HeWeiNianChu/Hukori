package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class FileMediaTriggersTest {
    private fun spec(provider:String,vararg pairs:Pair<String,JsonElement>)=TriggerSpec(provider=provider,configuration=mapOf(*pairs))
    @Test fun catalogTemplatesCanBeEditedButPublishedFileRulesRequireAnExplicitPath() {
        FileMediaTriggers.definitions.forEach(CapabilityRules::validate)
        for(provider in FileMediaTriggers.files)assertThrows(IllegalArgumentException::class.java) {
            CapabilityRules.validateTrigger(spec(provider))
        }
    }
    @Test fun strictCompletionRejectsUnprovenMovesAndRoundTripKeepsChoice() {
        val s=spec(FileMediaTriggers.FILE_WRITTEN,"watchPath" to JsonPrimitive("/storage/emulated/0/Download"))
        FileMediaTriggers.validate(s)
        val event=TriggerEvent(provider=s.provider,userId=0,values=mapOf("watchKey" to JsonPrimitive(FileMediaTriggers.watch(s).key),"path" to JsonPrimitive("/storage/emulated/0/Download/a"),
            "isDirectory" to JsonPrimitive(false),"completionEvidence" to JsonPrimitive("MOVED_IN")))
        assertFalse(FileMediaTriggers.matches(s,event))
        val relaxed=s.copy(configuration=s.configuration+("completion" to JsonPrimitive("MOVED_IN")))
        val restored=Wire.json.decodeFromString<TriggerSpec>(Wire.json.encodeToString(TriggerSpec.serializer(),relaxed))
        assertTrue(FileMediaTriggers.matches(restored,event))
        assertTrue(FileMediaTriggers.matches(s,event.copy(values=event.values+("completionEvidence" to JsonPrimitive("CLOSE_WRITE")))))
        assertFalse(FileMediaTriggers.matches(s,event.copy(values=event.values+("watchKey" to JsonPrimitive("0".repeat(64))))))
    }
    @Test fun publicationDeletionAndRecoveryHaveSeparateContracts() {
        val values=mapOf("uri" to JsonPrimitive("content://media/0123-4567/images/media/42"),"volume" to JsonPrimitive("0123-4567"),"mediaId" to JsonPrimitive(42),"mediaType" to JsonPrimitive("IMAGE"))
        val added=spec(FileMediaTriggers.MEDIA_ADDED)
        val pending=TriggerEvent(provider=added.provider,userId=10,values=values+mapOf("stage" to JsonPrimitive("INSERTED"),"published" to JsonPrimitive(false)))
        assertFalse(FileMediaTriggers.matches(added,pending))
        assertTrue(FileMediaTriggers.matches(added.copy(configuration=mapOf("addition" to JsonPrimitive("INSERTED"))),pending))
        assertTrue(FileMediaTriggers.matches(added,pending.copy(values=pending.values+("published" to JsonPrimitive(true)))))
        val deleted=spec(FileMediaTriggers.MEDIA_DELETED)
        val trash=pending.copy(provider=deleted.provider,values=values+("deletion" to JsonPrimitive("TRASHED")))
        assertFalse(FileMediaTriggers.matches(deleted,trash))
        assertTrue(FileMediaTriggers.matches(deleted.copy(configuration=mapOf("deletion" to JsonPrimitive("BOTH"))),trash))
        assertFalse(FileMediaTriggers.validEvent(trash.copy(values=values+("deletion" to JsonPrimitive("RESTORED")))))
    }
    @Test fun downloadPauseRetryAndCancelAreNeverTerminalEvents() {
        for(status in listOf(190,192,193,194,195,196,490)) {
            val e=TriggerEvent(provider=FileMediaTriggers.DOWNLOAD,userId=0,values=mapOf("downloadId" to JsonPrimitive(7),"status" to JsonPrimitive(status),"result" to JsonPrimitive("FAILURE")))
            assertFalse(status.toString(),FileMediaTriggers.validEvent(e))
        }
        val success=TriggerEvent(provider=FileMediaTriggers.DOWNLOAD,userId=0,values=mapOf("downloadId" to JsonPrimitive(7),"status" to JsonPrimitive(200),"result" to JsonPrimitive("SUCCESS")))
        assertTrue(FileMediaTriggers.matches(spec(success.provider),success))
        assertFalse(FileMediaTriggers.matches(spec(success.provider),success.copy(values=success.values+mapOf("status" to JsonPrimitive(404),"result" to JsonPrimitive("FAILURE")))))
    }
    @Test fun scalarBudgetsAndUnknownConfigurationFailClosed() {
        assertThrows(IllegalArgumentException::class.java) { FileMediaTriggers.validate(spec(FileMediaTriggers.FILE_CHANGED,"watchPath" to JsonPrimitive("/a/../b"))) }
        assertThrows(IllegalArgumentException::class.java) { FileMediaTriggers.validate(spec(FileMediaTriggers.MEDIA_ADDED,"pollInterval" to JsonPrimitive(1000))) }
        assertThrows(IllegalArgumentException::class.java) { FileMediaTriggers.validate(spec(FileMediaTriggers.MEDIA_DELETED,"types" to JsonArray(emptyList()))) }
        val saved=TriggerEvent(provider=FileMediaTriggers.SCREEN_RECORD,userId=0,values=mapOf("uri" to JsonPrimitive("content://media/external/video/media/4")))
        assertTrue(FileMediaTriggers.validEvent(saved))
        assertFalse(FileMediaTriggers.validEvent(saved.copy(values=saved.values+("bytes" to JsonArray(listOf(JsonPrimitive(1)))))))
        assertFalse(FileMediaTriggers.validEvent(saved.copy(values=mapOf("uri" to JsonPrimitive("file:///tmp/not-proof")))))
    }
}
