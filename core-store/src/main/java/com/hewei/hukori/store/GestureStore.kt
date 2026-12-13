package com.hewei.hukori.store

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import java.io.*
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID

/** Metadata is small; immutable, encrypted chunks share the rule transaction and logical backup. */
object GestureStore {
    const val META = "gesture.meta"
    const val DATA = "gesture.data"
    fun chunks(m: GestureMetadata) = ((m.bytes+GestureLimits.STORE_CHUNK_BYTES-1)/GestureLimits.STORE_CHUNK_BYTES).toInt()
    fun chunkKey(id: String, index: Int) = "$id/${index.toString().padStart(5,'0')}"
    private fun key(domain: String, id: String) = "e/${SearchIndex.hex(domain)}/${SearchIndex.hex(id)}"
    fun metadata(entry: P.Entry): GestureMetadata = Wire.json.decodeFromString<GestureMetadata>(entry.value.toStringUtf8()).also {
        it.validate(); require(it.id==entry.key && entry.domain==META)
    }
    fun metadata(store: RuleStore, id: String): GestureMetadata? { require(GestureCapabilities.validId(id)); return store.entry(META,id)?.let(::metadata) }
    fun entry(m: GestureMetadata, secret: Boolean = true) = P.Entry.newBuilder().setDomain(META).setKey(m.id)
        .setSecret(secret).setValue(ByteString.copyFromUtf8(Wire.json.encodeToString(m))).build()
    fun describe(file: File, name: String, id: String = UUID.randomUUID().toString()): GestureMetadata {
        require(file.length() in 1..GestureLimits.BYTES)
        val digest=MessageDigest.getInstance("SHA-256")
        val summary=DigestInputStream(file.inputStream().buffered(),digest).use(GestureCodec::validate)
        return GestureMetadata(id,name,digest.digest().joinToString(""){"%02x".format(it)},file.length(),summary.durationMs,
            summary.samples,summary.events,summary.segments,summary.geometry,System.currentTimeMillis(),summary.truncated,summary.reason).also { it.validate() }
    }
    fun put(m: GestureMetadata, file: File, secret: Boolean = true): P.Mutation {
        m.validate(); require(file.length()==m.bytes)
        val mutation=P.Mutation.newBuilder().addPuts(entry(m,secret))
        file.inputStream().buffered().use { input -> repeat(chunks(m)) { index ->
            val count=minOf(GestureLimits.STORE_CHUNK_BYTES.toLong(),m.bytes-index.toLong()*GestureLimits.STORE_CHUNK_BYTES).toInt()
            val bytes=ByteArray(count);DataInputStream(input).readFully(bytes)
            mutation.addPuts(P.Entry.newBuilder().setDomain(DATA).setKey(chunkKey(m.id,index)).setSecret(secret).setValue(ByteString.copyFrom(bytes)))
        };require(input.read()<0) }
        return mutation.build()
    }
    fun remove(m: GestureMetadata): P.Mutation = P.Mutation.newBuilder().addRemoves(P.Entry.newBuilder().setDomain(META).setKey(m.id))
        .addAllRemoves((0 until chunks(m)).map { P.Entry.newBuilder().setDomain(DATA).setKey(chunkKey(m.id,it)).build() }).build()
    /** Caller owns output. A concurrent delete yields an explicit failed transfer, never another gesture. */
    fun copy(store: RuleStore, m: GestureMetadata, output: OutputStream) {
        val digest=MessageDigest.getInstance("SHA-256");var length=0L
        repeat(chunks(m)) { i ->
            val data=store.entry(DATA,chunkKey(m.id,i))?.value ?: throw StoreException("gesture_missing","手势已被删除或数据不完整")
            require(data.size() in 1..GestureLimits.STORE_CHUNK_BYTES);length+=data.size();require(length<=m.bytes)
            val bytes=data.toByteArray();digest.update(bytes);output.write(bytes)
        }
        require(length==m.bytes && digest.digest().joinToString(""){"%02x".format(it)}==m.sha256) { "手势内容校验失败" }
    }
    /** Every store adapter calls this inside the durable transaction, including import and rename. */
    internal fun validateMutation(w: KeyValueStore.Reader, mutation: P.Mutation, decrypt: (P.Entry)->P.Entry) {
        val rows=mutation.putsList.filter { it.domain==META || it.domain==DATA }
        val removed=mutation.removesList.filter { it.domain==META || it.domain==DATA }
        if(rows.isEmpty() && removed.isEmpty())return
        require(rows.map { it.domain to it.key }.distinct().size==rows.size && removed.map { it.domain to it.key }.distinct().size==removed.size)
        require(rows.none { p->removed.any { it.domain==p.domain && it.key==p.key } })
        fun old(domain: String,id: String)=w.get(key(domain,id))?.let(P.Entry::parseFrom)?.let(decrypt)
        val incoming=rows.filter { it.domain==META }.associate { it.key to metadata(it) }
        val deletes=removed.filter { it.domain==META }.associate { it.key to (old(META,it.key)?.let(::metadata) ?: throw StoreException("gesture_missing")) }
        val data=rows.filter { it.domain==DATA }.associateBy { it.key }
        require(data.keys.all { it.substringBefore('/') in incoming }) { "禁止发布孤立的手势数据块" }
        require(removed.filter {it.domain==DATA}.map{it.key}.toSet()==deletes.values.flatMap{m->(0 until chunks(m)).map{chunkKey(m.id,it)}}.toSet()) { "删除手势必须完整删除所属数据块" }
        incoming.forEach { (id,m) ->
            val previous=old(META,id)?.let(::metadata)
            if(previous!=null) {
                require(m.copy(name=previous.name)==previous && data.keys.none {it.startsWith("$id/")}) { "手势内容不可覆盖；请生成新 ID" }
            } else {
                val entries=(0 until chunks(m)).map { i->data[chunkKey(id,i)] ?: error("手势数据不完整") }
                require(data.keys.count{it.startsWith("$id/")}==entries.size)
                require(entries.sumOf {it.value.size().toLong()}==m.bytes)
                entries.forEachIndexed{i,e->require(e.value.size()==minOf(GestureLimits.STORE_CHUNK_BYTES.toLong(),m.bytes-i.toLong()*GestureLimits.STORE_CHUNK_BYTES).toInt())}
                val digest=MessageDigest.getInstance("SHA-256")
                val stream=SequenceInputStream(Collections.enumeration(entries.map{it.value.newInput()}))
                val summary=DigestInputStream(stream,digest).use(GestureCodec::validate)
                require(digest.digest().joinToString(""){"%02x".format(it)}==m.sha256) { "手势摘要不符" }
                require(summary==GestureSummary(m.geometry,m.durationMs,m.samples,m.events,m.segments,m.reason,m.truncated)) { "手势元数据与内容不符" }
            }
        }
    }
}
