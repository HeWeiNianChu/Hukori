package com.hewei.hukori.store

import android.system.Os
import android.system.OsConstants
import com.google.protobuf.ByteString
import com.hewei.hukori.store.proto.StoreProto as P
import java.io.*
import java.security.MessageDigest

/** Logical backup preserves encrypted secret envelopes; never copies a live SQLite db without its WAL. */
object StoreBackup {
    private const val MAGIC=0x484b5331
    fun write(store: RuleStore,destination: File) {
        store.backupSource.verifyIntegrity()
        destination.parentFile!!.mkdirs()
        val staged=File(destination.path+".new")
        FileOutputStream(staged).use { file ->
            Os.chmod(staged.path,384)
            val out=DataOutputStream(BufferedOutputStream(file));val digest=MessageDigest.getInstance("SHA-256")
            out.writeInt(MAGIC)
            store.backupSource.read { reader ->
                var after=""
                while(true) {
                    val page=reader.scan("",after,200)
                    for((key,value) in page) {
                        val bytes=P.Kv.newBuilder().setKey(ByteString.copyFromUtf8(key)).setValue(ByteString.copyFrom(value)).build().toByteArray()
                        out.writeInt(bytes.size);out.write(bytes);digest.update(bytes)
                    }
                    if(page.size<200) break
                    after=page.last().first
                }
            }
            out.writeInt(0);out.write(digest.digest());out.flush();file.fd.sync()
        }
        verify(staged)
        Os.rename(staged.path,destination.path)
        syncDirectory(destination.parentFile!!)
    }
    fun verify(file: File,consume: (P.Kv)->Unit = {}) {
        DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
            check(input.readInt()==MAGIC) { "backup_header" };val digest=MessageDigest.getInstance("SHA-256")
            while(true) {
                val size=input.readInt();if(size==0) break
                require(size in 1..(IndexedRuleStore.BODY_BYTES+65536)) { "backup_record_size" }
                val bytes=ByteArray(size);input.readFully(bytes);digest.update(bytes);consume(P.Kv.parseFrom(bytes))
            }
            val expected=ByteArray(32);input.readFully(expected)
            check(MessageDigest.isEqual(expected,digest.digest()) && input.read()==-1) { "backup_checksum" }
        }
    }
    fun restore(file: File,empty: RuleStore) {
        verify(file)
        empty.backupSource.write { tx ->
            check(tx.scan("",limit=1).isEmpty()) { "restore_target_not_empty" }
            verify(file) { row -> tx.put(row.key.toStringUtf8(),row.value.toByteArray()) }
        }
        empty.afterRestore()
    }
    /** Layout, cursor identity and derived indexes may change; authoritative bytes must not. */
    fun verifyRestored(file: File,restored: RuleStore) {
        fun authoritative(key:String)=key!="m/instance"&&key!="m/layout"&&
            listOf("i/","c/","t/","tc/","h/").none(key::startsWith)
        val expected=MessageDigest.getInstance("SHA-256")
        verify(file){row->if(authoritative(row.key.toStringUtf8()))expected.update(row.toByteArray())}
        val actual=MessageDigest.getInstance("SHA-256")
        restored.backupSource.verifyIntegrity()
        restored.backupSource.read { reader->
            var after=""
            while(true) {
                val page=reader.scan("",after,200)
                for((key,value) in page)if(authoritative(key))actual.update(P.Kv.newBuilder()
                    .setKey(ByteString.copyFromUtf8(key)).setValue(ByteString.copyFrom(value)).build().toByteArray())
                if(page.size<200)break
                after=page.last().first
            }
        }
        check(MessageDigest.isEqual(expected.digest(),actual.digest())){"restored_authority_mismatch"}
    }
    fun syncDirectory(dir: File) {
        val fd=Os.open(dir.path,OsConstants.O_RDONLY,0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }
}
