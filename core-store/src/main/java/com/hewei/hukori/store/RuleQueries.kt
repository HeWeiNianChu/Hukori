package com.hewei.hukori.store

import com.google.protobuf.ByteString
import com.hewei.hukori.store.proto.StoreProto as P
import java.security.MessageDigest

internal data class QueryVersion(val generation:Long,val instance:ByteArray)
internal object RuleQueries {
    data class Prepared(val query:P.Query,val version:QueryVersion,val hash:ByteArray,val start:String,val prefix:String) {
        fun finish(cards:List<Pair<String,P.Card>>,total:Long):P.Page {
            val result=P.Page.newBuilder().setGeneration(version.generation).setTotal(total)
            var bytes=32
            var last=start
            for((key,card) in cards) {
                if(key<=start)continue
                if(result.cardsCount>=query.limit || bytes+card.serializedSize+8>IndexedRuleStore.PAGE_BYTES-512) {
                    result.nextCursor=cursor(last);break
                }
                result.addCards(card);bytes+=card.serializedSize+8;last=key
            }
            return result.build()
        }
        fun cursor(last:String):ByteString=P.Cursor.newBuilder().setGeneration(version.generation)
            .setQueryHash(ByteString.copyFrom(hash)).setLastKey(ByteString.copyFromUtf8(last)).build().toByteString()
    }
    fun version(reader:KeyValueStore.Reader)=QueryVersion(
        reader.get("m/generation")?.toString(Charsets.UTF_8)?.toLong() ?: 0,
        reader.get("m/instance") ?: ByteArray(0))
    fun prepare(input:P.Query,version:QueryVersion):Prepared {
        require(input.kind in 0..2 && input.sort in 0..4 && input.text.length<=256)
        val q=input.toBuilder().setLimit(if(input.limit==0)50 else input.limit.coerceIn(1,200)).clearCursor().build()
        val hash=MessageDigest.getInstance("SHA-256").digest(q.toByteArray()+version.instance)
        val cursor=if(input.cursor.isEmpty)null else P.Cursor.parseFrom(input.cursor)
        if(cursor!=null&&(cursor.generation!=version.generation||!cursor.queryHash.toByteArray().contentEquals(hash)))throw StoreException("stale_cursor")
        return Prepared(q,version,hash,cursor?.lastKey?.toStringUtf8().orEmpty(),prefix(q))
    }
    fun prefix(q:P.Query)="i/${q.kind}/${if(q.filterGroup)SearchIndex.hex(q.group) else "*"}/${if(q.enabledOnly)1 else 0}/${sortIndex(q)}/"
    const val SORT_COUNT = 5
    val indexes = 0 until SORT_COUNT * 2
    fun sortIndex(q: P.Query) = q.sort + if(q.reverse) SORT_COUNT else 0
    // The terminator makes keys prefix-free. Reversing the alphabet reverses the ENTIRE
    // group order (including equal-value IDs), while the pin partition always stays first.
    private const val ALPHABET = "/0123456789abcdef"
    fun sortKey(c:P.Card,sort:Int):String {
        val order=when(sort % SORT_COUNT) {
            1 -> SearchIndex.hex(c.name)
            2 -> SearchIndex.signed(c.updatedAt)
            3 -> SearchIndex.signed(if(c.createdAt == 0L)c.order else c.createdAt)
            4 -> "${if(c.enabled)0 else 1}/${SearchIndex.hex(c.name)}"
            else -> SearchIndex.signed(c.order)
        }
        val suffix="$order/${SearchIndex.hex(c.id)}/"
        val directed=if(sort < SORT_COUNT)suffix else buildString(suffix.length) {
            suffix.forEach { append(ALPHABET[ALPHABET.lastIndex - ALPHABET.indexOf(it)]) }
        }
        return "${if(c.pinned)0 else 1}/$directed"
    }
    fun matches(c:P.Card,q:P.Query)=(q.kind==0||c.command==(q.kind==1))&&(!q.filterGroup||c.group==q.group)&&
        (!q.pinnedOnly||c.pinned)&&(!q.enabledOnly||c.enabled)&&(q.text.isEmpty()||c.name.contains(q.text,true)||c.description.contains(q.text,true))
    fun scan(reader:KeyValueStore.Reader,input:P.Query):P.Page {
        val prepared=prepare(input,version(reader));val candidates=ArrayList<Pair<String,P.Card>>()
        var after=""
        while(true) {
            val rows=reader.scan("r/",after,200)
            for((_,bytes) in rows) {
                val c=P.Card.parseFrom(bytes)
                if(matches(c,prepared.query))candidates.add(prepared.prefix+sortKey(c,sortIndex(prepared.query)) to c)
            }
            if(rows.size<200)break
            after=rows.last().first
        }
        candidates.sortBy{it.first}
        return prepared.finish(candidates,candidates.size.toLong())
    }
}

data class ReadIndexStatus(val state:String="standalone",val sourceRevision:Long=0,val indexedRevision:Long=0,val pendingRules:Int=0,val detail:String="")
