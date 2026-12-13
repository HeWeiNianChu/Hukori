package com.hewei.hukori.store

/** Ordered byte storage. Every write is a durable atomic transaction, including index updates. */
interface KeyValueStore : AutoCloseable {
    val engine: String
    fun verifyIntegrity() {}
    fun <T> read(block: (Reader) -> T): T
    fun <T> write(block: (Writer) -> T): T
    interface Reader {
        fun get(key: String): ByteArray?
        fun getMany(keys: List<String>): Map<String,ByteArray> = keys.mapNotNull { k -> get(k)?.let { k to it } }.toMap()
        fun sizes(keys:List<String>):Map<String,Int> = getMany(keys).mapValues{it.value.size}
        fun scanSizes(prefix:String,after:String="",limit:Int=200):List<Pair<String,Int>> = scan(prefix,after,limit).map{it.first to it.second.size}
        fun scan(prefix: String, after: String = "", limit: Int = 200): List<Pair<String, ByteArray>>
    }
    interface Writer : Reader { fun put(key: String, value: ByteArray); fun delete(key: String) }
}
