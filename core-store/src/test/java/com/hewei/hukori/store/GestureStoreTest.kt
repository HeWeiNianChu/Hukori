package com.hewei.hukori.store

import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test
import java.io.*

class GestureStoreTest {
    private fun recording():File=File.createTempFile("hukori-gesture-test-",".hkg").apply {
        outputStream().use { s->GestureCodec.Writer(s).use{w->
            w.append(GesturePacket.Geometry(GestureGeometry(100,200,0)))
            val down=GestureMotion(0,0,listOf(GesturePointer(0,1)),listOf(GestureSample(0,listOf(GestureCoords(10f,20f)))))
            w.append(GesturePacket.Motion(down));w.append(GesturePacket.Motion(down.copy(action=1,samples=listOf(GestureSample(10,down.samples[0].coords)))))
            w.append(GesturePacket.End("STOPPED",false))
        } }
    }
    @Test fun atomicChunksMetadataRenameAndDelete() {
        val store=IndexedRuleStore(MemoryKv());val file=recording()
        try {
            val meta=GestureStore.describe(file,"手势");store.commit(GestureStore.put(meta,file,false))
            assertEquals(meta,GestureStore.metadata(store,meta.id))
            val out=ByteArrayOutputStream();GestureStore.copy(store,meta,out);assertArrayEquals(file.readBytes(),out.toByteArray())
            store.commit(P.Mutation.newBuilder().addPuts(GestureStore.entry(meta.copy(name="新名称"),false)).build())
            assertEquals(meta.id,GestureStore.metadata(store,meta.id)!!.id)
            assertThrows(Exception::class.java){store.commit(P.Mutation.newBuilder().addPuts(GestureStore.entry(meta.copy(durationMs=11),false)).build())}
            store.commit(GestureStore.remove(meta));assertNull(GestureStore.metadata(store,meta.id));assertTrue(store.entries(GestureStore.DATA).isEmpty())
        } finally {file.delete();store.close()}
    }
    @Test fun corruptOrPartialImportDoesNotPublishMetadataOrChunks() {
        val store=IndexedRuleStore(MemoryKv());val file=recording()
        try {
            val meta=GestureStore.describe(file,"手势");val put=GestureStore.put(meta,file,false)
            assertThrows(Exception::class.java){store.commit(put.toBuilder().removePuts(1).build())}
            assertNull(GestureStore.metadata(store,meta.id));assertTrue(store.entries(GestureStore.DATA).isEmpty())
            assertThrows(Exception::class.java){store.commit(put.toBuilder().setPuts(0,GestureStore.entry(meta.copy(sha256="0".repeat(64)),false)).build())}
            assertTrue(store.entries(GestureStore.META).isEmpty())
        } finally {file.delete();store.close()}
    }
    @Test fun readbackDigestFailureRemainsFailureEvenAfterAllBytesWereWritten() {
        val store=IndexedRuleStore(MemoryKv());val file=recording()
        try {
            val meta=GestureStore.describe(file,"校验失败");store.commit(GestureStore.put(meta,file,false))
            val output=ByteArrayOutputStream()
            assertThrows(IllegalArgumentException::class.java) { GestureStore.copy(store,meta.copy(sha256="0".repeat(64)),output) }
            assertArrayEquals(file.readBytes(),output.toByteArray())
        } finally {file.delete();store.close()}
    }
    @Test fun encryptedLogicalBackupPayloadRestoresGestureAndRuleAtomically() {
        val key=javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val codec=SecretCodec { key }
        val kv=MemoryKv();val store=IndexedRuleStore(kv,codec);val restored=IndexedRuleStore(MemoryKv(),codec)
        val file=recording();val backup=File.createTempFile("hukori-gesture-backup-",".hkb")
        try {
            val meta=GestureStore.describe(file,"备份手势")
            val rule=RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=GestureCapabilities.PLAY,
                configuration=mapOf("gestureId" to kotlinx.serialization.json.JsonPrimitive(meta.id)))))
            val mutation=GestureStore.put(meta,file).toBuilder().addUpserts(RuleCodec.encode(rule)).build()
            kv.fail=true
            assertThrows(Exception::class.java) { store.commit(mutation) }
            assertNull(store.rule(rule.id));assertNull(GestureStore.metadata(store,meta.id))
            kv.fail=false;store.commit(mutation)
            // Host fixture follows StoreBackup's logical wire format. Android chmod/rename/fsync
            // of StoreBackup.write is intentionally not represented as a host/device test.
            val digest=java.security.MessageDigest.getInstance("SHA-256")
            DataOutputStream(backup.outputStream()).use { out ->
                out.writeInt(0x484b5331)
                store.backupSource.read { reader -> reader.scan("",limit=1000).forEach { (name,bytes) ->
                    if(name.startsWith("e/")) {
                        val row=P.Entry.parseFrom(bytes)
                        if(row.domain==GestureStore.DATA) {
                            assertTrue(row.secret)
                            assertFalse(row.value.toByteArray().contentEquals(file.readBytes()))
                        }
                    }
                    val row=P.Kv.newBuilder().setKey(com.google.protobuf.ByteString.copyFromUtf8(name))
                        .setValue(com.google.protobuf.ByteString.copyFrom(bytes)).build().toByteArray()
                    out.writeInt(row.size);out.write(row);digest.update(row)
                } }
                out.writeInt(0);out.write(digest.digest())
            }
            restored.backupSource.write { tx -> tx.scan("",limit=1000).forEach { tx.delete(it.first) } }
            StoreBackup.verify(backup);StoreBackup.restore(backup,restored);StoreBackup.verifyRestored(backup,restored)
            assertEquals(meta,GestureStore.metadata(restored,meta.id));assertEquals(rule,RuleCodec.decode(restored.rule(rule.id)!!))
            val bytes=ByteArrayOutputStream();GestureStore.copy(restored,meta,bytes);assertArrayEquals(file.readBytes(),bytes.toByteArray())
        } finally { file.delete();backup.delete();store.close();restored.close() }
    }

}
