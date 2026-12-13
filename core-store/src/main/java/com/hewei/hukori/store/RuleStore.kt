package com.hewei.hukori.store

import com.google.protobuf.ByteString
import com.hewei.hukori.model.Wire
import com.hewei.hukori.model.isCommand
import com.hewei.hukori.store.proto.StoreProto as P
import java.security.MessageDigest
import java.util.UUID

class StoreException(val code: String, message: String = code) : IllegalStateException(message)
interface RuleStore : AutoCloseable {
    val engine: String
    val backupSource: KeyValueStore
    fun readIndexStatus():ReadIndexStatus=ReadIndexStatus()
    fun rebuildReadIndex() {}
    fun afterRestore() {}
    fun generation(): Long
    fun query(query: P.Query): P.Page
    fun rule(id: String): P.Rule?
    fun entry(domain: String, key: String): P.Entry?
    fun entries(domain: String, after: String = "", limit: Int = 200): List<P.Entry>
    fun commit(mutation: P.Mutation): P.Commit
    fun observeRuleStates(ids: Set<String>, callback: (SavedRuleSnapshot) -> Unit): AutoCloseable =
        throw StoreException("rule_state_observation_unavailable")
}

/** All adapters share indexes, codec, query semantics and transaction boundaries. */
open class IndexedRuleStore(val kv: KeyValueStore, private val secrets: SecretCodec? = null, internal val compact:Boolean=false, private val trackReplica:Boolean=compact) : RuleStore {
    private val ruleStates = SavedRuleStates()
    override fun observeRuleStates(ids: Set<String>, callback: (SavedRuleSnapshot) -> Unit) = ruleStates.subscribe(ids, { id ->
        rule(id)?.card?.let { SavedRuleState(!it.command, it.enabled) }
    }, callback)
    override val backupSource get()=kv
    override val engine get() = kv.engine
    init { kv.read {
        val schema=it.get("m/schema")?.toString(Charsets.UTF_8)
        if(schema!=null && schema!="1")throw StoreException("unsupported_store_schema")
        val layout=it.get("m/layout")?.toString(Charsets.UTF_8)
        if(layout!=null&&layout!=if(compact)"compact-v1" else "indexed-v1")throw StoreException("store_layout_mismatch")
    }; upgradeLibrary() }
    companion object {
        const val PAGE_BYTES = 256 * 1024
        const val BODY_BYTES = 4 * 1024 * 1024
        private val empty = ByteArray(0)
        private fun id(value: String) = SearchIndex.hex(value)
        private fun bodyKey(value: String) = "b/${id(value)}"
        private fun cardKey(value: String) = "r/${id(value)}"
        private fun entryKey(domain: String,key: String) = "e/${id(domain)}/${id(key)}"
        private fun number(r: KeyValueStore.Reader,key: String) = r.get(key)?.toString(Charsets.UTF_8)?.toLong() ?: 0
        private fun generation(r: KeyValueStore.Reader) = number(r,"m/generation")
        private fun sortKey(c:P.Card,sort:Int)=RuleQueries.sortKey(c,sort)
        private fun prefixes(c: P.Card): List<String> = buildList {
            for(kind in listOf(0,if(c.command) 1 else 2)) for(group in listOf("*",id(c.group)))
                for(enabled in if(c.enabled) listOf(0,1) else listOf(0)) for(sort in RuleQueries.indexes)
                    add("i/$kind/$group/$enabled/$sort/")
        }
        private fun prefix(q:P.Query)=RuleQueries.prefix(q)
        private fun matches(c:P.Card,q:P.Query)=RuleQueries.matches(c,q)
    }

    /** One atomic, restartable upgrade. Original commands are retained before removing conditions. */
    private fun upgradeLibrary() {
        if(kv.read { it.get("m/command-library")?.toString(Charsets.UTF_8)=="3" ||
                (it.get("m/schema")==null && it.scan("r/","",1).isEmpty()) }) return
        kv.write { w ->
            if(w.get("m/command-library")?.toString(Charsets.UTF_8) == "3") return@write
            if(!compact) for(prefix in listOf("i/", "c/", "t/", "tc/")) {
                while(true) { val keys=w.scan(prefix,"",200); if(keys.isEmpty())break; keys.forEach{w.delete(it.first)} }
            }
            var after=""; var count=0
            val revision=number(w,"m/rules-revision")+1
            while(true) {
                val rows=w.scan("r/",after,200)
                for((key,bytes) in rows) {
                    val card=P.Card.parseFrom(bytes)
                    val body=w.get(bodyKey(card.id))?.let(P.Rule::parseFrom)
                    var nextCard=card.toBuilder().apply { if(createdAt==0L)createdAt=card.order }.build()
                    val next=body?.toBuilder()?.setCard(nextCard)?.apply {
                        if(card.command && (conditionsCount>0 || hasHook() || triggersCount>0)) {
                            val backupKey="command-library-v3:${card.id}"
                            val backup=P.Entry.newBuilder().setDomain("migration-backup").setKey(backupKey).setValue(body.toByteString()).build()
                            if(w.get(entryKey(backup.domain,backup.key))==null)w.put(entryKey(backup.domain,backup.key),backup.toByteArray())
                            clearConditions(); clearHook(); clearTriggers(); triggersDefined=true; automatic=false; conditionMode=0
                            // Method/summary and their search indexes must describe the normalized command.
                            nextCard=RuleCodec.card(RuleCodec.decode(build()))
                            setCard(nextCard)
                        }
                    }?.build()
                    w.put(key,nextCard.toByteArray())
                    if(next!=null)w.put(bodyKey(card.id),next.toByteArray())
                    if(!compact)updateIndexes(w,null,nextCard)
                    if(trackReplica) {
                        val dirty="h/dirty/${id(card.id)}"
                        if(w.get(dirty)==null)w.put("h/pending",(number(w,"h/pending")+1).toString().toByteArray())
                        w.put(dirty,revision.toString().toByteArray())
                    }
                    count++
                }
                if(rows.size<200)break
                after=rows.last().first
            }
            if(count>0) {
                w.put("m/generation",(number(w,"m/generation")+1).toString().toByteArray())
                w.put("m/rules-revision",revision.toString().toByteArray())
            }
            w.put("m/command-library","3".toByteArray())
        }
    }

    override fun generation() = kv.read { generation(it) }
    override fun rule(id: String) = kv.read { it.get(bodyKey(id))?.let(P.Rule::parseFrom) }
    override fun entry(domain: String,key: String): P.Entry? = kv.read { it.get(entryKey(domain,key))?.let(P.Entry::parseFrom)?.let(::decrypt) }
    override fun entries(domain: String,after: String,limit: Int): List<P.Entry> {
        require(limit in 1..200)
        return kv.read { r -> r.scan("e/${id(domain)}/",if(after.isEmpty()) "" else entryKey(domain,after),limit)
            .map { decrypt(P.Entry.parseFrom(it.second)) } }
    }
    private fun decrypt(e: P.Entry) = if(e.secret) e.toBuilder().setValue(ByteString.copyFrom(
        (secrets ?: throw StoreException("key_unavailable")).decrypt(e.domain,e.key,e.value.toByteArray()))).build() else e
    override fun query(query:P.Query):P.Page=kv.read { r -> querySnapshot(r,query) }
    internal open fun querySnapshot(reader:KeyValueStore.Reader,query:P.Query):P.Page=if(compact)RuleQueries.scan(reader,query) else indexedQuery(reader,query,null)
    internal fun queryAt(query:P.Query,version:QueryVersion):P.Page=kv.read { indexedQuery(it,query,version) }
    private fun indexedQuery(r:KeyValueStore.Reader,query:P.Query,version:QueryVersion?):P.Page {
        val prepared=RuleQueries.prepare(query,version ?: RuleQueries.version(r))
        val q=prepared.query;val gen=prepared.version.generation;val hash=prepared.hash;val start=prepared.start
        val base=prefix(q)
        val scanPrefix=base+if(q.pinnedOnly) "0/" else ""
        val page=P.Page.newBuilder().setGeneration(gen)
        val terms=SearchIndex.query(q.text)
        var last=start; var more=false
        fun append(key: String,card: P.Card): Boolean {
            val needed=card.serializedSize+8
            if(page.cardsCount>=q.limit || page.build().serializedSize+needed>PAGE_BYTES-512) { more=true;return false }
            page.addCards(card);last=key;return true
        }
        if(terms.isNotEmpty()) {
            val ranked=terms.sortedBy { number(r,"tc/$it") }
            val first="t/${ranked.first()}/"
            val candidates=ArrayList<Pair<String,P.Card>>()
            var termAfter=""
            while(true) {
                val rows=r.scan(first,termAfter,200)
                var ids=rows.map { it.first.removePrefix(first) }
                for(term in ranked.drop(1)) {
                    val found=r.getMany(ids.map { "t/$term/$it" })
                    ids=ids.filter { "t/$term/$it" in found }
                }
                for(bytes in r.getMany(ids.map { "r/$it" }).values) {
                    val c=P.Card.parseFrom(bytes)
                    if(matches(c,q))candidates.add(base+sortKey(c,RuleQueries.sortIndex(q)) to c)
                }

                if(rows.size<200) break
                termAfter=rows.last().first
            }
            candidates.sortBy { it.first };page.total=candidates.size.toLong()
            for((key,c) in candidates) if(key>start && !append(key,c)) break
        } else {
            page.total=number(r,"c/$scanPrefix")
            var after=start
            loop@while(true) {
                val rows=r.scan(scanPrefix,after,128)
                for((key,value) in rows) {
                    val c=P.Card.parseFrom(value)
                    if(!append(key,c)) break@loop
                }
                if(rows.size<128) break
                after=rows.last().first
            }
        }
        if(more) page.nextCursor=P.Cursor.newBuilder().setGeneration(gen).setQueryHash(ByteString.copyFrom(hash))
            .setLastKey(ByteString.copyFromUtf8(last)).build().toByteString()
        return page.build()
    }
    private fun updateIndexes(w:KeyValueStore.Writer,old:P.Card?,next:P.Card?) {
        fun ordering(c:P.Card?):Map<String,ByteArray> = if(c==null)emptyMap() else prefixes(c).associate { p -> p+sortKey(c,p.substringBeforeLast('/').substringAfterLast('/').toInt()) to c.toByteArray() }
        val before=ordering(old);val after=ordering(next)
        before.keys.filter { it !in after }.forEach(w::delete)
        after.forEach { (key,value)->if(before[key]?.contentEquals(value)!=true)w.put(key,value) }
        fun counters(c:P.Card?)=if(c==null)emptySet() else prefixes(c).flatMap { if(c.pinned)listOf("c/$it","c/${it}0/") else listOf("c/$it") }.toSet()
        val beforeCounts=counters(old);val afterCounts=counters(next)
        fun increment(key:String,delta:Int){w.put(key,(number(w,key)+delta).coerceAtLeast(0).toString().toByteArray())}
        (beforeCounts-afterCounts).forEach {increment(it,-1)};(afterCounts-beforeCounts).forEach{increment(it,1)}
        val beforeTerms=old?.let {SearchIndex.terms(it.name,it.description)}.orEmpty()
        val afterTerms=next?.let {SearchIndex.terms(it.name,it.description)}.orEmpty()
        (beforeTerms-afterTerms).forEach { w.delete("t/$it/${id(old!!.id)}");increment("tc/$it",-1) }
        (afterTerms-beforeTerms).forEach { w.put("t/$it/${id(next!!.id)}",empty);increment("tc/$it",1) }
    }
    override fun commit(mutation: P.Mutation): P.Commit = ruleStates.committed { commitObserved(mutation) }
    private fun commitObserved(mutation: P.Mutation): P.Commit {
        require(mutation.upsertsCount+mutation.deletesCount<=10000 && mutation.putsCount+mutation.removesCount<=20000)
        require(mutation.upsertsList.map { it.card.id }.distinct().size==mutation.upsertsCount) { "duplicate_id" }
        mutation.upsertsList.forEach { p ->
            require(!p.hasHook() || p.hook.serializedSize<=128*1024) { "hook_spec_too_large" }
            require(!p.hasHook() || p.hook.toBuilder().clearExpressions().build().serializedSize<=8192) { "hook_metadata_too_large" }
            require(p.card.serializedSize<=32*1024) { "card_too_large" }
            require(p.serializedSize<=BODY_BYTES && p.card.name.length<=128 && p.card.description.length<=8192 && p.card.group.length<=64)
            val rule=RuleCodec.decode(p);Wire.validateRuleForRuntime(rule)
            require(!rule.isCommand || rule.conditions.isEmpty()) { "一键指令只允许动作" }
            require(RuleCodec.card(rule)==p.card.toBuilder().apply { if(createdAt==0L)createdAt=order }.build()) { "invalid_card" }
        }
        val encrypted=mutation.putsList.map { e ->
            require(e.domain.length in 1..64 && e.key.length in 1..256 && e.value.size()<=BODY_BYTES && !e.chunked)
            if(e.secret) e.toBuilder().setValue(ByteString.copyFrom((secrets ?: throw StoreException("key_unavailable"))
                .encrypt(e.domain,e.key,e.value.toByteArray()))).build() else e
        }
        val hash=MessageDigest.getInstance("SHA-256").digest(mutation.toByteArray())
        var applied = false
        val committed = kv.write { w ->
            val replayKey="m/request/${id(mutation.requestId)}"
            if(mutation.requestId.isNotBlank()) w.get(replayKey)?.let { saved ->
                if(!saved.copyOfRange(0,32).contentEquals(hash)) throw StoreException("request_id_reused")
                return@write P.Commit.parseFrom(saved.copyOfRange(32,saved.size))
            }
            applied = true
            w.put("m/schema","1".toByteArray())
            w.put("m/command-library","3".toByteArray())
            w.put("m/layout",(if(compact)"compact-v1" else "indexed-v1").toByteArray())
            if(w.get("m/instance")==null)w.put("m/instance",UUID.randomUUID().toString().toByteArray())
            val old=generation(w)
            if(mutation.expectedGeneration!=0L && mutation.expectedGeneration!=old) throw StoreException("conflict")
            CapabilityCatalog.update(w, mutation, ::decrypt)
            GestureStore.validateMutation(w, mutation, ::decrypt)
            val affected=(mutation.deletesList+mutation.upsertsList.map { it.card.id }).distinct()
            val updates=mutation.upsertsList.associateBy { it.card.id }
            val revision=number(w,"m/rules-revision")+if(affected.isNotEmpty())1 else 0
            w.put("m/rules-revision",revision.toString().toByteArray())
            affected.forEach { value ->
                val oldCard=w.get(cardKey(value))?.let(P.Card::parseFrom)
                val next=updates[value]
                if(!compact)updateIndexes(w,oldCard,next?.card)
                else if(trackReplica) {
                    val dirty="h/dirty/${id(value)}"
                    if(w.get(dirty)==null)w.put("h/pending",(number(w,"h/pending")+1).toString().toByteArray())
                    w.put(dirty,revision.toString().toByteArray())
                }
                if(next==null){
                    w.delete(cardKey(value));w.delete(bodyKey(value))
                    // Parameter tombstones share the rule-deletion transaction, including after a crash/restart.
                    val parameters=entryKey(CommandParameterStorage.domain(value),"")
                    while(true){val entries=w.scan(parameters,"",200);if(entries.isEmpty())break;entries.forEach{w.delete(it.first)}}
                    w.delete(entryKey(CommandParameterStorage.INITIALIZED,value))
                }
                else{w.put(bodyKey(value),next.toByteArray());w.put(cardKey(value),next.card.toByteArray())}
            }
            mutation.removesList.forEach { w.delete(entryKey(it.domain,it.key)) }
            encrypted.forEach { w.put(entryKey(it.domain,it.key),it.toByteArray()) }
            val modifiesConfig=affected.isNotEmpty() || (encrypted+mutation.removesList).any { it.domain !in setOf("history","draft","execution-draft","migration-backup") }
            val gen=old+if(modifiesConfig || old==0L) 1 else 0
            w.put("m/generation",gen.toString().toByteArray())
            val result=P.Commit.newBuilder().setId(UUID.randomUUID().toString()).setGeneration(gen).setDurable(true).addAllAffectedIds(affected).build()
            if(mutation.requestId.isNotBlank()) {
                w.put(replayKey,hash+result.toByteArray())
                val slot="m/replay-slot/${number(w,"m/replay-index")%1024}"
                w.get(slot)?.toString(Charsets.UTF_8)?.let { if(it!=replayKey) w.delete(it) }
                w.put(slot,replayKey.toByteArray());w.put("m/replay-index",(number(w,"m/replay-index")+1).toString().toByteArray())
            }
            result
        }
        // kv.write has acknowledged durability. The original mutation is still the committed
        // value, even if a UI/script writer immediately follows it with the opposite switch.
        if (applied && committed.affectedIdsCount > 0) {
            val updates = mutation.upsertsList.associateBy { it.card.id }
            ruleStates.publish(committed.affectedIdsList.associateWith { id ->
                updates[id]?.card?.let { SavedRuleState(!it.command, it.enabled) }
            })
        }
        return committed
    }
    /** Derived rows are committed as a batch; primary ciphertext/settings never enter this store. */
    internal fun applyReplica(rows:List<Pair<String,ByteArray?>>) {
        kv.write { w ->
            rows.forEach { (encoded,bytes)->
                val old=w.get("r/$encoded")?.let(P.Card::parseFrom)
                val rule=bytes?.let(P.Rule::parseFrom)
                updateIndexes(w,old,rule?.card)
                if(rule==null){w.delete("b/$encoded");w.delete("r/$encoded")}
                else{w.put("b/$encoded",bytes);w.put("r/$encoded",rule.card.toByteArray())}
            }
        }
    }
    override fun afterRestore() {
        ruleStates.invalidate()
        kv.write { w->
            // Restore can cross adapters/layouts. Reconstruct only the target's derived structures.
            for(prefix in listOf("i/","c/","t/","tc/","h/")) {
                var after=""
                while(true){val rows=w.scan(prefix,after,200);rows.forEach{w.delete(it.first)};if(rows.size<200)break;after=rows.last().first}
            }
            w.put("m/instance",UUID.randomUUID().toString().toByteArray())
            w.put("m/layout",(if(compact)"compact-v1" else "indexed-v1").toByteArray())
            if(!compact){var after="";while(true){val rows=w.scan("r/",after,200);rows.forEach{updateIndexes(w,null,P.Card.parseFrom(it.second))};if(rows.size<200)break;after=rows.last().first}}
        }
    }
    override fun close() { ruleStates.invalidate(close = true); kv.close() }
}
