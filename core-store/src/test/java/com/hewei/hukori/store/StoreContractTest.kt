package com.hewei.hukori.store

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test
import java.util.TreeMap
import javax.crypto.KeyGenerator

class MemoryKv : KeyValueStore {
    private var data=TreeMap<String,ByteArray>()
    var fail=false
    override val engine="memory-test"
    private inner class Tx(val map: TreeMap<String,ByteArray>) : KeyValueStore.Writer {
        override fun get(key: String)=map[key]
        override fun scan(prefix: String,after: String,limit: Int)=map.tailMap(maxOf(prefix,after),true).entries
            .asSequence().takeWhile { it.key.startsWith(prefix) }.filter { it.key>after }.take(limit).map { it.key to it.value }.toList()
        override fun put(key: String,value: ByteArray) { map[key]=value }
        override fun delete(key: String) { map.remove(key) }
    }
    @Synchronized override fun <T> read(block:(KeyValueStore.Reader)->T)=block(Tx(data))
    @Synchronized override fun <T> write(block:(KeyValueStore.Writer)->T): T {
        val staged=TreeMap(data);val result=block(Tx(staged));if(fail) error("fsync failure");data=staged;return result
    }
    override fun close() {}
}
class StoreContractTest {
    private fun rule(i: Int)=RuleDefinition(id="id-$i",name="规则 $i",updatedAt=i.toLong(),description="测试 ${if(i%2==0) "AbCΣσς" else "电量状态"}",
        group="g${i%4}",order=i.toLong(),pinned=i%7==0,hook=if(i%2==0) null else HookSpec(),enabled=i%3==0,
        actions=listOf(ScriptNode(id="node-$i",source="'$i';")))
    private fun mutation(vararg r: RuleDefinition)=P.Mutation.newBuilder().addAllUpserts(r.map(RuleCodec::encode)).build()
    @Test fun binaryRoundtripAndUnknownFields() {
        val r=rule(1).copy(locals=mapOf("unset" to VariableValue(isSet=false),"empty" to VariableValue(items=emptyList())))
        val encoded=RuleCodec.encode(r);assertEquals(r,RuleCodec.decode(encoded))
        val unknown=encoded.toByteArray()+byteArrayOf(0x98.toByte(),0x06,0x01)
        val kv=MemoryKv();val store=IndexedRuleStore(kv);store.commit(P.Mutation.newBuilder().addUpserts(P.Rule.parseFrom(unknown)).build())
        assertArrayEquals(unknown,store.rule(r.id)!!.toByteArray())
    }
    @Test fun cursorPagesSortFilterAndNoBodyRead() {
        val store=IndexedRuleStore(MemoryKv());val data=(1..203).map(::rule);store.commit(mutation(*data.toTypedArray()))
        for(sort in 0..2) for(kind in 0..2) {
            var q=P.Query.newBuilder().setSort(sort).setKind(kind).setLimit(17).build();val ids=ArrayList<String>()
            do { val p=store.query(q);ids+=p.cardsList.map { it.id };q=q.toBuilder().setCursor(p.nextCursor).build() } while(!q.cursor.isEmpty)
            val candidates=data.filter { kind==0 || (it.hook==null)==(kind==1) }
            val sorted=when(sort){1->candidates.sortedBy { it.name };2->candidates.sortedBy { it.updatedAt };else->candidates.sortedBy { it.order }}.sortedByDescending { it.pinned }
            assertEquals(sorted.map { it.id },ids)
        }
        val p=store.query(P.Query.newBuilder().setFilterGroup(true).setGroup("g1").setEnabledOnly(true).build())
        assertEquals(data.count { it.group=="g1" && it.enabled }.toLong(),p.total)
    }
    @Test fun unicodeContainsAndIndexDeletion() {
        val store=IndexedRuleStore(MemoryKv());val data=(1..55).map(::rule);store.commit(mutation(*data.toTypedArray()))
        for(text in listOf("a","Ab","abc","Σ","ς","电","状态","不存在")) {
            val p=store.query(P.Query.newBuilder().setText(text).setLimit(200).build())
            assertEquals(data.filter { it.name.contains(text,true)||it.description.contains(text,true) }.map { it.id }.toSet(),p.cardsList.map { it.id }.toSet())
        }
        store.commit(P.Mutation.newBuilder().addDeletes("id-2").build())
        assertFalse(store.query(P.Query.newBuilder().setText("abc").build()).cardsList.any { it.id=="id-2" })
        store.commit(mutation(rule(4).copy(description="other")))
        assertFalse(store.query(P.Query.newBuilder().setText("abc").build()).cardsList.any { it.id=="id-4" })
    }
    @Test fun failedDurabilityDoesNotAdvanceGenerationOrIndexes() {
        val kv=MemoryKv();val store=IndexedRuleStore(kv);store.commit(mutation(rule(1)));val gen=store.generation();kv.fail=true
        assertThrows(IllegalStateException::class.java) { store.commit(mutation(rule(2))) }
        assertEquals(gen,store.generation());assertNull(store.rule("id-2"));assertEquals(1L,store.query(P.Query.getDefaultInstance()).total)
    }
    @Test fun conflictStaleCursorAndIdempotency() {
        val store=IndexedRuleStore(MemoryKv());val m=mutation(rule(1),rule(2)).toBuilder().setRequestId("same").build()
        val result=store.commit(m);assertEquals(result,store.commit(m))
        assertThrows(StoreException::class.java) { store.commit(m.toBuilder().addDeletes("id-1").build()) }
        val page=store.query(P.Query.newBuilder().setLimit(1).build())
        store.commit(mutation(rule(3)))
        assertThrows(StoreException::class.java) { store.query(P.Query.newBuilder().setLimit(1).setCursor(page.nextCursor).build()) }
        assertThrows(StoreException::class.java) { store.commit(mutation(rule(4)).toBuilder().setExpectedGeneration(result.generation).build()) }
    }
    @Test fun authenticatedSecretsBindDomainAndKey() {
        val key=KeyGenerator.getInstance("AES").apply { init(256) }.generateKey();val codec=SecretCodec { key }
        val a=codec.encrypt("tokens","a","secret".toByteArray());val b=codec.encrypt("tokens","a","secret".toByteArray())
        assertFalse(a.contentEquals(b));assertEquals("secret",codec.decrypt("tokens","a",a).toString(Charsets.UTF_8))
        assertThrows(StoreException::class.java) { codec.decrypt("tokens","b",a) }
        val corrupted=a.copyOf();corrupted[corrupted.lastIndex]=(corrupted.last().toInt() xor 1).toByte()
        assertThrows(StoreException::class.java) { codec.decrypt("tokens","a",corrupted) }
        val kv=MemoryKv();val store=IndexedRuleStore(kv,codec)
        store.commit(P.Mutation.newBuilder().addPuts(P.Entry.newBuilder().setDomain("tokens").setKey("a").setSecret(true).setValue(ByteString.copyFromUtf8("secret"))).build())
        assertEquals("secret",store.entry("tokens","a")!!.value.toStringUtf8())
    }
    @Test fun moreThanLegacy100Rules() {
        val store=IndexedRuleStore(MemoryKv());store.commit(mutation(*(1..1000).map(::rule).toTypedArray()))
        assertEquals(1000L,store.query(P.Query.getDefaultInstance()).total);assertEquals(50,store.query(P.Query.getDefaultInstance()).cardsCount)
    }
    @Test fun updatesKeepIndependentQueryResultsConsistent() {
        val store=IndexedRuleStore(MemoryKv());val expected=(1..80).associate { it.toString() to rule(it) }.toMutableMap()
        store.commit(mutation(*expected.values.toTypedArray()))
        repeat(40){i->
            val key=(i+1).toString();val old=expected.getValue(key)
            val next=old.copy(name="改名 $i",description=if(i%2==0)"new" else old.description,pinned=!old.pinned,group="moved",enabled=!old.enabled)
            expected[key]=next;store.commit(mutation(next))
        }
        val keep=expected.values.filter{it.enabled && it.group=="moved" && it.pinned}.map{it.id}.toSet()
        val q=P.Query.newBuilder().setEnabledOnly(true).setPinnedOnly(true).setFilterGroup(true).setGroup("moved").setLimit(200).build()
        val page=store.query(q);assertEquals(keep,page.cardsList.map{it.id}.toSet());assertEquals(keep.size.toLong(),page.total)
        val search=store.query(P.Query.newBuilder().setText("new").setLimit(200).build())
        assertEquals(expected.values.count{it.description.contains("new")}.toLong(),search.total)
    }

    @Test fun supplementaryCaseFoldingDoesNotLoseMatches() {
        val store=IndexedRuleStore(MemoryKv());val text="prefix 𐐀 σ I suffix"
        store.commit(mutation(rule(1).copy(name=text)))
        for(query in listOf("𐐨","ς","i","𐐀 σ")) {
            assertEquals("query=$query folded=${SearchIndex.fold(query)}",text.contains(query,true),store.query(P.Query.newBuilder().setText(query).build()).cardsCount==1)
        }
    }

    @Test fun oversizedMetadataCannotCreateAnUnpageableRule() {
        val store=IndexedRuleStore(MemoryKv())
        assertThrows(IllegalArgumentException::class.java) {
            store.commit(mutation(rule(1).copy(icon="x".repeat(40*1024))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.commit(mutation(rule(1).copy(hook=HookSpec(className="x".repeat(10*1024)))))
        }
        assertEquals(0L,store.query(P.Query.getDefaultInstance()).total)
    }

}
