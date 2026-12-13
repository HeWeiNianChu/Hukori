package com.hewei.hukori.store

import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test

class LibraryOrderingTest {
    private val records=(0..87).map { i -> newCommandDefinition(i%2==0).copy(id="r-$i",name=listOf("A","AA","A /", "a","中文","😀")[i%6],
        description="查找",createdAt=(i%7+1).toLong(),updatedAt=(i%3+1).toLong(),order=i.toLong(),enabled=i%2==0 && i%3==0,pinned=i%4==0) }
    private fun pageIds(store:RuleStore,q:P.Query):List<String> {
        var query=q;val result=mutableListOf<String>()
        do {val page=store.query(query);result+=page.cardsList.map{it.id};query=query.toBuilder().setCursor(page.nextCursor).build()}while(!query.cursor.isEmpty)
        return result
    }
    @Test fun everySortReversesTheFullPinnedAndUnpinnedGroupsAcrossPageBoundaries() {
        for(compact in listOf(false,true))IndexedRuleStore(MemoryKv(),compact=compact).use { s ->
            s.commit(P.Mutation.newBuilder().addAllUpserts(records.map(RuleCodec::encode)).build())
            for(sort in 0..4)for(kind in 0..2)for(text in listOf("","查找")) {
                val q=P.Query.newBuilder().setKind(kind).setSort(sort).setLimit(7).setText(text).build()
                val candidates=records.filter{kind==0 || it.isCommand==(kind==1)}
                val comparator=when(sort) {
                    0->compareBy<RuleDefinition>{it.order}
                    1->compareBy{it.name}
                    2->compareBy{it.updatedAt}
                    3->compareBy{it.createdAt}
                    else->compareBy<RuleDefinition>{!it.enabled}.thenBy{it.name}
                }.thenBy{it.id}
                val expected=candidates.sortedWith(comparator).sortedBy{!it.pinned}.map{it.id}
                assertEquals(expected,pageIds(s,q))
                val reversed=listOf(true,false).flatMap { pin->candidates.filter{it.pinned==pin}.sortedWith(comparator.reversed()).map{it.id} }
                assertEquals(reversed,pageIds(s,q.toBuilder().setReverse(true).build()))
                assertEquals(reversed.size,reversed.distinct().size)
            }
        }
    }
    @Test fun oldLibraryUpgradeBacksUpConditionsAndRebuildsBothDirectionsExactlyOnce() {
        val kv=MemoryKv()
        val legacy=RuleCodec.encode(newCommandDefinition(true).copy(id="legacy",name="旧指令",order=123)).toBuilder()
            .setCard(RuleCodec.card(newCommandDefinition(true).copy(id="legacy",name="旧指令",order=123)).toBuilder().clearCreatedAt())
            .addConditions(P.Node.newBuilder().setId("old-condition").setSource("true").setEnabled(true)).build()
        kv.write { w->w.put("m/schema","1".toByteArray());w.put("m/layout","indexed-v1".toByteArray());w.put("m/generation","9".toByteArray())
            w.put("r/${SearchIndex.hex("legacy")}",legacy.card.toByteArray());w.put("b/${SearchIndex.hex("legacy")}",legacy.toByteArray()) }
        val store=IndexedRuleStore(kv)
        assertEquals(0,store.rule("legacy")!!.conditionsCount);assertEquals(123,store.rule("legacy")!!.card.createdAt)
        assertEquals(legacy, P.Rule.parseFrom(store.entry("migration-backup","command-library-v3:legacy")!!.value))
        assertEquals(listOf("legacy"),pageIds(store,P.Query.newBuilder().setSort(3).setReverse(true).build()))
        val generation=store.generation()
        IndexedRuleStore(kv).use {assertEquals(generation,it.generation())}
    }
    @Test fun migrationAlsoRefreshesCardsForExplicitDirectCommandsWithLegacyHooks() {
        val kv=MemoryKv()
        val rule=newCommandDefinition(true).copy(id="hooked-direct",name="旧数据",hook=HookSpec(methodName="oldHook"),triggers=null,
            actions=listOf(ScriptNode(source="42")))
        val legacy=RuleCodec.encode(rule)
        assertEquals("oldHook",legacy.card.method)
        kv.write { w->w.put("m/schema","1".toByteArray());w.put("m/layout","indexed-v1".toByteArray())
            w.put("r/${SearchIndex.hex(rule.id)}",legacy.card.toByteArray());w.put("b/${SearchIndex.hex(rule.id)}",legacy.toByteArray()) }
        IndexedRuleStore(kv).use { s ->
            val normalized=s.rule(rule.id)!!
            assertFalse(normalized.hasHook())
            assertEquals(RuleCodec.card(RuleCodec.decode(normalized)),normalized.card)
            assertEquals("",normalized.card.method)
            assertEquals("JS",normalized.card.summary)
            assertEquals(0,s.query(P.Query.newBuilder().setText("oldHook").build()).cardsCount)
            assertEquals(legacy,P.Rule.parseFrom(s.entry("migration-backup","command-library-v3:${rule.id}")!!.value))
        }
    }
    @Test fun annotationsRoundtripAndDirectionInvalidatesCursor() {
        val r=records.first().copy(actions=listOf(ScriptNode(note="注释",source="42")))
        assertEquals(r,RuleCodec.decode(RuleCodec.encode(r)))
        val s=IndexedRuleStore(MemoryKv());s.commit(P.Mutation.newBuilder().addAllUpserts(records.map(RuleCodec::encode)).build())
        val q=P.Query.newBuilder().setSort(3).setLimit(1).build();val first=s.query(q)
        assertThrows(StoreException::class.java) {s.query(q.toBuilder().setReverse(true).setCursor(first.nextCursor).build())}
    }
}
