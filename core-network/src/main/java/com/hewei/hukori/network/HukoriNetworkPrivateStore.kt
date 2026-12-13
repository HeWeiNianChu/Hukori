package com.hewei.hukori.network

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.hewei.hukori.model.*
import com.hewei.hukori.store.SecretCodec
import com.hewei.hukori.store.SQLiteKeyValueStore
import kotlinx.serialization.Serializable
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@Serializable data class HukoriDownloadRecord(val spec:HukoriDownloadSpec,val snapshot:HukoriDownloadTaskSnapshot,
    val checkpoint:HukoriDownloadCheckpoint=HukoriDownloadCheckpoint(),val lease:String="",val recoverable:Boolean=true,val storageAttempted:Boolean=false)
interface HukoriDownloadStore {
    fun tasks():List<HukoriDownloadRecord>
    fun save(record:HukoriDownloadRecord)
    fun removeTask(id:String)
}
/** Private, FULL/WAL transactions; credentials and task/checkpoint data have per-record AEAD. */
class HukoriNetworkPrivateStore(context:Context):Closeable,HukoriCookiePersistence,HukoriDownloadStore {
    private val directory=File(context.noBackupFilesDir,"hukori-network")
    private val store=SQLiteKeyValueStore(directory)
    private val key:SecretKey by lazy { synchronized(keyLock) {
        cachedKey ?: RandomAccessFile(File(directory,".key-create.lock"),"rw").use { file -> file.channel.lock().use {
        val keys=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey("hukori.network.v1",null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("hukori.network.v1",KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setUserAuthenticationRequired(false).build())
        }.generateKey()
        } }.also { cachedKey=it }
    } }
    private val secrets=SecretCodec { key }
    fun get(domain:String,id:String):String?=store.read { tx -> tx.get("$domain/$id")?.let { secrets.decrypt(domain,id,it).toString(Charsets.UTF_8) } }
    fun put(domain:String,id:String,value:String) { require(id.length in 1..128 && value.toByteArray().size<=2*1024*1024); val encrypted=secrets.encrypt(domain,id,value.toByteArray()); store.write { it.put("$domain/$id",encrypted) } }
    fun remove(domain:String,id:String) { store.write { it.delete("$domain/$id") } }
    override fun tasks():List<HukoriDownloadRecord> = store.read { tx ->
        tx.scan("task/","",1024).map { (key,bytes) -> Wire.json.decodeFromString<HukoriDownloadRecord>(secrets.decrypt("task",key.removePrefix("task/"),bytes).toString(Charsets.UTF_8)) }
    }
    fun task(id:String):HukoriDownloadRecord?=get("task",id)?.let { Wire.json.decodeFromString(it) }
    override fun save(record:HukoriDownloadRecord)=put("task",record.snapshot.id,Wire.json.encodeToString(record))
    override fun removeTask(id:String)=remove("task",id)
    override fun read(key:String)=get("cookie",key)
    override fun write(key:String,value:String) {
        val bytes=value.toByteArray();require(bytes.size<=512*1024)
        val encrypted=if(value=="[]")null else secrets.encrypt("cookie",key,bytes)
        store.write { HukoriCookieStoreBudget.write(it,key,encrypted) }
    }
    override fun close()=store.close()
    companion object { private val keyLock=Any(); private var cachedKey:SecretKey?=null }
}
