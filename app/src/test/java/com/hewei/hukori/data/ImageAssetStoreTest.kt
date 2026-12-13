package com.hewei.hukori.data

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.nio.file.Files

class ImageAssetStoreTest {
    private fun fixture(block:(File,ImageAssetStore)->Unit) {
        val root=Files.createTempDirectory("hukori-images-test-").toFile()
        try { block(root,ImageAssetStore(root) { require(it.length()>0) }) } finally { root.deleteRecursively() }
    }
    private fun ImageAssetStore.add(value:Int)=byteArrayOf(value.toByte()).inputStream().use(::import)
    @Test fun stagedWritesKeepBothVersionsAndOlderFinalizersCannotUndoNewSaves() = fixture { _,store ->
        val (a,first)=store.add(1);val (b,second)=store.add(2)
        store.owner("rule:r",setOf(a));first.close()
        val old=store.stage(mapOf("rule:r" to setOf(b)))
        val newer=store.stage(mapOf("rule:r" to setOf(a)));second.close()
        store.collectUnused();store.acquire(a).close();store.acquire(b).close()
        newer();old();store.collectUnused()
        store.acquire(a).close()
        assertThrows(IllegalStateException::class.java) { store.acquire(b) }
    }
    @Test fun noOpOwnerSupersedesAStagedDeletion() = fixture { _,store ->
        val (a,lease)=store.add(3);store.owner("draft:r",setOf(a));lease.close()
        val deletion=store.stage(mapOf("draft:r" to emptySet()))
        store.owner("draft:r",setOf(a));deletion();store.collectUnused()
        store.acquire(a).close()
    }
    @Test fun liveExecutionAndWorkingDraftsProtectOriginalsAfterDurableOwnerRemoval() = fixture { _,store ->
        val (a,lease)=store.add(4);store.owner("rule:r",setOf(a));store.working("editor:r",setOf(a))
        store.owner("rule:r",emptySet());store.collectUnused();assertTrue(lease.file.isFile)
        lease.close();store.collectUnused();store.acquire(a).close()
        store.working("editor:r",emptySet());store.collectUnused()
        assertThrows(IllegalStateException::class.java) { store.acquire(a) }
    }
    @Test fun durableOwnersSurviveRestartAndImportsDeduplicate() = fixture { root,store ->
        val (a,first)=store.add(5);val (again,second)=store.add(5)
        assertEquals(a,again);assertEquals(first.file,second.file)
        store.owner("rule:r",setOf(a));first.close();second.close()
        val restarted=ImageAssetStore(root) { }
        restarted.collectUnused();restarted.acquire(a).use { assertArrayEquals(byteArrayOf(5),it.file.readBytes()) }
        assertEquals(1,root.listFiles()!!.count { it.extension=="image" })
    }
    @Test fun clearingStoredRootsPreservesRecoveryAndLiveOwnersAndSupersedesOldWrites() = fixture { _,store ->
        val (a,first)=store.add(10);val (b,second)=store.add(11)
        store.owner("rule:r",setOf(a));store.owner("component:c",setOf(a));store.owner("draft:legacy:d",setOf(a))
        store.owner("draft:node:recovery",setOf(b));store.working("editor:r",setOf(a))
        val old=store.stage(mapOf("rule:r" to setOf(a)))
        val clear=store.stageClearStored()
        first.close();second.close();clear();old();store.collectUnused()
        store.acquire(a).close();store.acquire(b).close()
        store.working("editor:r",emptySet());store.collectUnused()
        assertThrows(IllegalStateException::class.java) { store.acquire(a) }
        store.acquire(b).close()
        store.endDraft("node:recovery");store.collectUnused()
        assertThrows(IllegalStateException::class.java) { store.acquire(b) }
    }
    @Test fun damagedIndexPreservesFilesAndRejectsEvenNoOpOwnershipWrites() = fixture { root,store ->
        val (a,lease)=store.add(6);store.owner("rule:r",setOf(a));lease.close()
        File(root,"owners.json").writeText("broken")
        val restarted=ImageAssetStore(root) { };restarted.collectUnused()
        restarted.acquire(a).close()
        assertThrows(IllegalStateException::class.java) { restarted.stage(mapOf("rule:unknown" to emptySet())) }
        assertThrows(IllegalStateException::class.java) { restarted.owner("rule:unknown",emptySet()) }
    }
    @Test fun validationAndByteBudgetFailuresLeaveNoOriginalOrTemporaryFile() = fixture { root,store ->
        val input=object:InputStream() {
            var remaining=WallpaperAction.MAX_BYTES+1
            override fun read()=if(remaining-->0)0 else -1
            override fun read(buffer:ByteArray,off:Int,len:Int):Int { if(remaining<=0)return -1;val count=minOf(len,remaining);buffer.fill(0,off,off+count);remaining-=count;return count }
        }
        assertThrows(IllegalArgumentException::class.java) { store.import(input) }
        assertTrue(root.listFiles()!!.none { it.extension in setOf("image","tmp") })
        val invalid=ImageAssetStore(File(root,"invalid")) { error("bad image") }
        assertThrows(IllegalStateException::class.java) { invalid.add(9) }
        assertTrue(File(root,"invalid").listFiles()!!.isEmpty())
    }
    @Test fun workingRootsDoNotReadOrCreateDiskState() {
        val parent=Files.createTempDirectory("hukori-images-lazy-").toFile();val root=File(parent,"not-created")
        try { ImageAssetStore(root) { }.working("editor:r",setOf("a".repeat(64)));assertFalse(root.exists()) }
        finally { parent.deleteRecursively() }
    }
}
