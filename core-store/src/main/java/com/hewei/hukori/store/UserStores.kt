package com.hewei.hukori.store

import android.system.Os
import com.google.protobuf.ByteString
import com.hewei.hukori.store.proto.StoreProto as P
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import java.util.concurrent.locks.ReentrantReadWriteLock

/** Production uses the selected default; alternative engines remain available to owned benchmarks. */
class UserStores(private val root:File=File("/data/system/hukori"),private val standaloneEngines:Boolean=false):AutoCloseable {
    data class Opened(val store:RuleStore,val readOnly:Boolean=false,val problem:String="")
    private val opened=HashMap<Int,Opened>()
    private val maintenance=ConcurrentHashMap<Int,ReentrantLock>()
    private val access=ConcurrentHashMap<Int,ReentrantReadWriteLock>()
    fun <T> withUser(user:Int,exclusive:Boolean=false,block:()->T):T {
        val lock=access.computeIfAbsent(user){ReentrantReadWriteLock()}
        return if(exclusive)lock.write{block()}else lock.read{block()}
    }
    private fun maintenanceLock(user:Int)=maintenance.computeIfAbsent(user){ReentrantLock()}
    fun directory(userId:Int):File {require(userId in 0..21474);return File(root,"users/$userId")}
    private fun privateDir(dir:File):File {
        check(!java.nio.file.Files.isSymbolicLink(dir.toPath())){"symlink_not_allowed"}
        check(dir.isDirectory||dir.mkdirs());Os.chmod(dir.path,448);return dir
    }
    @Synchronized fun selection():String? {
        if(!standaloneEngines)return StoreFactory.DEFAULT
        return File(root,"device/engine").takeIf{it.isFile}?.readText()?.trim()?.also{require(it in StoreFactory.engines)}
    }
    @Synchronized fun select(engine:String) {
        require(engine in StoreFactory.engines)
        if(!standaloneEngines){require(engine==StoreFactory.DEFAULT){"product_backend_is_fixed"};return}
        val old=selection();if(old!=null&&old!=engine)throw StoreException("engine_migration_required")
        privateDir(root);val device=privateDir(File(root,"device"));val file=File(device,"engine.new")
        java.io.FileOutputStream(file).use{it.write(engine.toByteArray());it.fd.sync()};Os.chmod(file.path,384)
        Os.rename(file.path,File(device,"engine").path);StoreBackup.syncDirectory(device)
    }
    private fun primaryName(dir:File):String {
        val marker=File(dir,"active-store")
        if(marker.isFile) {
            val name=marker.readText().trim()
            require(name.matches(Regex("primary|(?:hybrid|store)-[a-f0-9-]+"))){"invalid_active_store"}
            return name
        }
        return "primary"
    }
    private fun setPrimary(dir:File,name:String) {
        val staged=File(dir,"active-store.new")
        java.io.FileOutputStream(staged).use{it.write(name.toByteArray());it.fd.sync()};Os.chmod(staged.path,384)
        Os.rename(staged.path,File(dir,"active-store").path);StoreBackup.syncDirectory(dir)
    }
    private fun open(engine:String,at:File,user:Int)=StoreFactory.open(engine,at,SecretCodec.system(user))
    private fun engineMarker(at:File)=File(at,"backend-kind")
    private fun existingEngine(at:File):String? {
        val marker=engineMarker(at)
        if(marker.isFile)return marker.readText().trim().also{require(it in StoreFactory.engines){"unknown_backend_marker"}}
        fun relational(file:File):Boolean=android.database.sqlite.SQLiteDatabase.openDatabase(file.path,null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY or android.database.sqlite.SQLiteDatabase.NO_LOCALIZED_COLLATORS).use{db->
            db.rawQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('cards','bodies','meta')",null).use{it.moveToFirst();it.getInt(0)==3}
        }
        return when{File(at,"authority/store.db").isFile->if(relational(File(at,"authority/store.db")))"hybrid-optimized" else "hybrid"
            File(at,"store.db").isFile->if(relational(File(at,"store.db")))"sqlite-relational" else "sqlite"
            File(at,"data.mdb").isFile->"lmdb";else->null}
    }
    private fun markEngine(at:File,engine:String){
        val staged=File(at,"backend-kind.new")
        java.io.FileOutputStream(staged).use{it.write(engine.toByteArray());it.fd.sync()};Os.chmod(staged.path,384)
        Os.rename(staged.path,engineMarker(at).path);StoreBackup.syncDirectory(at)
    }
    @Synchronized fun get(userId:Int):Opened=opened.getOrPut(userId) {
        val engine=selection() ?: throw StoreException("selection_required")
        privateDir(root);privateDir(File(root,"users"));val dir=privateDir(directory(userId))
        var primary=privateDir(File(dir,primaryName(dir)))
        try {
            val old=existingEngine(primary)
            // JNI batching does not change the standalone LMDB on-disk format.
            val sameLmdbLayout=old in setOf("lmdb","lmdb-batch")&&engine in setOf("lmdb","lmdb-batch")
            if(old!=null&&old!=engine&&!sameLmdbLayout) {
                val backup=File(privateDir(File(dir,"backups")),"pre-$engine-${UUID.randomUUID()}.hkb")
                StoreFactory.open(old,primary,SecretCodec.system(userId),automatic=false).use{StoreBackup.write(it,backup)}
                val name="store-${UUID.randomUUID()}";val next=privateDir(File(dir,name))
                StoreFactory.open(engine,next,SecretCodec.system(userId),automatic=false).use{
                    StoreBackup.restore(backup,it)
                    StoreBackup.verifyRestored(backup,it)
                }
                // Publish only after full restore and verification; keep the complete old directory.
                markEngine(next,engine);setPrimary(dir,name);primary=next
            }
            val store=open(engine,primary,userId)
            try{if(!engineMarker(primary).isFile)markEngine(primary,engine)}catch(e:Throwable){store.close();throw e}
            Opened(store)
        } catch(e:Exception) {
            val backup=File(dir,"backups/latest.hkb")
            if(!backup.exists())throw StoreException("store_unavailable","原库已保留：${e.message}")
            StoreBackup.verify(backup)
            val recovery=privateDir(File(dir,"recovery-${UUID.randomUUID()}"))
            val recovered=StoreFactory.open(engine,recovery,SecretCodec.system(userId),automatic=false)
            try {StoreBackup.restore(backup,recovered);Opened(recovered,true,"原库不可读，正在显示备份；需要显式恢复")}
            catch(failure:Exception){recovered.close();throw failure}
        }
    }
    @Synchronized fun markReadOnly(userId:Int,reason:String){opened[userId]?.let{opened[userId]=it.copy(readOnly=true,problem=reason.take(512))}}
    fun backup(userId:Int)=withUser(userId){maintenanceLock(userId).withLock {
        val current=get(userId);check(!current.readOnly);StoreBackup.write(current.store,File(directory(userId),"backups/latest.hkb"))
    }}
    fun restore(userId:Int)=withUser(userId,true){maintenanceLock(userId).withLock{restoreLocked(userId)}}
    @Synchronized private fun restoreLocked(userId:Int) {
        val dir=directory(userId);val backup=File(dir,"backups/latest.hkb");StoreBackup.verify(backup)
        val engine=selection() ?: throw StoreException("selection_required")
        val name="store-${UUID.randomUUID()}";val staged=privateDir(File(dir,name))
        val restored=StoreFactory.open(engine,staged,SecretCodec.system(userId),automatic=false)
        try{StoreBackup.restore(backup,restored)}finally{restored.close()}
        markEngine(staged,engine)
        opened.remove(userId)?.store?.close()
        setPrimary(dir,name) // old active directory is preserved, including for standalone test modes
    }
    fun clear(userId:Int)=withUser(userId,true){maintenanceLock(userId).withLock{clearLocked(userId)}}
    @Synchronized private fun clearLocked(userId:Int) {
        opened.remove(userId)?.store?.close();val dir=directory(userId)
        check(dir.canonicalPath.startsWith(root.canonicalPath+File.separator))
        check(!dir.exists()||dir.deleteRecursively()){"clear_failed"};SecretCodec.deleteSystemKey(userId)
        get(userId).store.commit(P.Mutation.newBuilder().addPuts(P.Entry.newBuilder().setDomain("migration").setKey("app-v1")
            .setValue(ByteString.copyFromUtf8("explicitly-cleared"))).build())
    }
    @Synchronized override fun close(){opened.values.forEach{it.store.close()};opened.clear()}
}
