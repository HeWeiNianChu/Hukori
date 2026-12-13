package com.hewei.hukori.store

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.protobuf.ByteString
import com.hewei.hukori.store.proto.StoreProto as P
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecretCodec(private val key: ()->SecretKey) {
    private fun aad(domain: String,id: String) = "hukori:secret:v1:$domain:$id".toByteArray()
    fun encrypt(domain: String,id: String,value: ByteArray): ByteArray {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key());cipher.updateAAD(aad(domain,id))
        return P.Secret.newBuilder().setVersion(1).setNonce(ByteString.copyFrom(cipher.iv))
            .setCiphertext(ByteString.copyFrom(cipher.doFinal(value))).build().toByteArray()
    }
    fun decrypt(domain: String,id: String,value: ByteArray): ByteArray {
        try {
            val envelope=P.Secret.parseFrom(value)
            require(envelope.version==1 && envelope.nonce.size()==12)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,envelope.nonce.toByteArray()));cipher.updateAAD(aad(domain,id))
            return cipher.doFinal(envelope.ciphertext.toByteArray())
        } catch(e: Exception) { throw StoreException("secret_unavailable",e.message ?: "Secret authentication failed") }
    }
    companion object {
        private val keys=java.util.concurrent.ConcurrentHashMap<Int,SecretKey>()
        private val locks=java.util.concurrent.ConcurrentHashMap<Int,Any>()
        fun system(userId: Int) = SecretCodec {
            keys[userId] ?: synchronized(locks.computeIfAbsent(userId){Any()}) {
            keys[userId] ?: run {
            val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val alias="hukori.store.v1.user.$userId"
            (store.getKey(alias,null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setUserAuthenticationRequired(false).build())
            }.generateKey()
            }.also{keys[userId]=it}
            }
        }
        fun deleteSystemKey(userId: Int) {synchronized(locks.computeIfAbsent(userId){Any()}){
            KeyStore.getInstance("AndroidKeyStore").apply { load(null);deleteEntry("hukori.store.v1.user.$userId") };keys.remove(userId)
        }}
    }
}
