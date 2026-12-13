package com.hewei.hukori.network

import com.hewei.hukori.store.KeyValueStore

/** Persisted names are user-owned, not an LRU cache: never silently evict another account.
 * The check and write run in the same SQLite write transaction, using size-only index scans. */
internal object HukoriCookieStoreBudget {
    const val MAX_SESSIONS=256
    const val MAX_ENCRYPTED_BYTES=512*1024+64
    fun write(tx:KeyValueStore.Writer,key:String,encrypted:ByteArray?) {
        require(key.length in 1..128)
        val address="cookie/$key"
        if(encrypted==null) { tx.delete(address);return }
        require(encrypted.size<=MAX_ENCRYPTED_BYTES)
        if(address !in tx.sizes(listOf(address)) && tx.scanSizes("cookie/","",MAX_SESSIONS).size>=MAX_SESSIONS)
            throw HukoriNetworkException("COOKIE_STORAGE_CAPACITY","命名持久 Cookie 会话达到 256 个上限，请复用已有会话或使用本动作会话")
        tx.put(address,encrypted)
    }
}
