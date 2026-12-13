package com.hewei.hukori.store

import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import java.security.MessageDigest
import java.util.Base64

/** Catalog indexes contain metadata only. Definitions stay in encrypted, immutable entries. */
object CapabilityCatalog {
    const val VERSION_DOMAIN = "capability.version"
    const val ARCHIVE_DOMAIN = "capability.archive"
    private fun hex(value: String) = SearchIndex.hex(value)
    private fun entryKey(domain: String, key: String) = "e/${hex(domain)}/${hex(key)}"
    private fun cardKey(id: String) = "c/card/${hex(id)}"
    private fun sort(card: CapabilityCard) = "${hex(SearchIndex.fold(card.name))}/${hex(card.id)}"
    private fun groups(card: CapabilityCard) = listOf("*", card.kind.name).flatMap { kind -> listOf("*", hex(card.category)).map { "$kind/$it" } }
    private fun text(c: CapabilityCard) = listOf(c.name, c.description, c.category, c.keywords.joinToString(" ")).joinToString("\n")
    private fun terms(c: CapabilityCard) = SearchIndex.terms(c.name, text(c))
    private fun indexes(c: CapabilityCard): Set<String> = if(c.archived) setOf("c/archive/${sort(c)}") else buildSet {
        groups(c).forEach { group -> add("c/list/$group/${sort(c)}") }
        terms(c).forEach { term -> add("c/term/$term/${sort(c)}") }
    }
    fun definition(store: RuleStore, ref: CapabilityRef): CapabilityDefinition = BuiltinCapabilities.find(ref.id, ref.version)
        ?: store.entry(VERSION_DOMAIN, ref.key)?.let { Wire.json.decodeFromString<CapabilityDefinition>(it.value.toStringUtf8()) }
        ?: throw StoreException("component_missing", "组件版本不存在：${ref.key}")
    fun entry(definition: CapabilityDefinition, secret: Boolean = true): P.Entry {
        CapabilityRules.validate(definition);require(!definition.builtin) { "内置组件不可覆盖" }
        return P.Entry.newBuilder().setDomain(VERSION_DOMAIN).setKey(definition.key).setSecret(secret)
            .setValue(ByteString.copyFromUtf8(Wire.json.encodeToString(definition))).build()
    }
    /** Called inside the rule/entry transaction, before any changes become visible. */
    internal fun update(w: KeyValueStore.Writer, mutation: P.Mutation, decrypt: (P.Entry) -> P.Entry) {
        require(mutation.removesList.none { it.domain == VERSION_DOMAIN }) { "已发布版本不可删除；请归档组件" }
        val incoming = mutation.putsList.filter { it.domain == VERSION_DOMAIN }.associate { e ->
            val d = Wire.json.decodeFromString<CapabilityDefinition>(e.value.toStringUtf8())
            CapabilityRules.validateForRuntime(d);require(e.key == d.key && !d.builtin) { "组件标识无效" }
            w.get(entryKey(VERSION_DOMAIN, e.key))?.let { old ->
                val previous = Wire.json.decodeFromString<CapabilityDefinition>(decrypt(P.Entry.parseFrom(old)).value.toStringUtf8())
                require(previous == d) { "已发布版本不可修改：${d.key}" }
            }
            d.key to d
        }
        fun resolve(ref: CapabilityRef): CapabilityDefinition = incoming[ref.key] ?: BuiltinCapabilities.find(ref.id, ref.version)
            ?: w.get(entryKey(VERSION_DOMAIN, ref.key))?.let { Wire.json.decodeFromString<CapabilityDefinition>(decrypt(P.Entry.parseFrom(it)).value.toStringUtf8()) }
            ?: throw StoreException("component_missing", "组件版本不存在：${ref.key}")
        mutation.upsertsList.forEach { p -> CapabilityRules.resolveForRuntime(RuleCodec.decode(p), ::resolve).also(Wire::validateRuleForRuntime) }
        ContextMenuCatalog.validate(w,mutation,decrypt,::resolve)
        val incomingById = incoming.values.groupBy { it.id }
        val archives = mutation.putsList.filter { it.domain == ARCHIVE_DOMAIN }.associate { it.key to it.value.toStringUtf8().toBooleanStrict() }
        val restored = mutation.removesList.filter { it.domain == ARCHIVE_DOMAIN }.map { it.key }.toSet()
        val ids = incomingById.keys + archives.keys + restored
        val termDeltas = HashMap<String, Long>()
        ids.forEach { id ->
            require(!id.startsWith("builtin."))
            val old = w.get(cardKey(id))?.let { Wire.json.decodeFromString<CapabilityCard>(it.toString(Charsets.UTF_8)) }
            val latest = incomingById[id]?.maxByOrNull { it.version }
            require(latest == null || old == null || old.kind == latest.kind) { "组件类型不能跨版本改变" }
            val archive = archives[id] ?: if(id in restored) false else old?.archived ?: false
            val next = (if(latest != null && (old == null || latest.version >= old.version)) latest.card() else old)?.copy(archived = archive)
                ?: throw StoreException("component_missing")
            val oldTerms=old?.takeUnless{it.archived}?.let(::terms).orEmpty()
            val newTerms=next.takeUnless{it.archived}?.let(::terms).orEmpty()
            (oldTerms-newTerms).forEach { term -> termDeltas[term] = (termDeltas[term] ?: 0L) - 1L }
            (newTerms-oldTerms).forEach { term -> termDeltas[term] = (termDeltas[term] ?: 0L) + 1L }
            old?.let { indexes(it).forEach(w::delete) }
            val encoded = Wire.json.encodeToString(next).toByteArray()
            w.put(cardKey(id), encoded)
            indexes(next).forEach { w.put(it, id.toByteArray()) }
        }
        // A common search term is written once per transaction, not once per component.
        termDeltas.forEach { (term, delta) -> if(delta != 0L) {
            val key = "c/count/$term"
            val nextCount = ((w.get(key)?.toString(Charsets.UTF_8)?.toLong() ?: 0L) + delta).coerceAtLeast(0L)
            if(nextCount == 0L) w.delete(key) else w.put(key, nextCount.toString().toByteArray())
        } }
        val upserts = mutation.upsertsList.associateBy { it.card.id }
        (upserts.keys + mutation.deletesList).forEach { id ->
            val previous = w.get("b/${hex(id)}")?.let { RuleCodec.decode(P.Rule.parseFrom(it)) }
            previous?.componentRefs()?.map { it.key }?.toSet()?.forEach { w.delete("c/use/${hex(it)}/${hex(id)}") }
            upserts[id]?.let { p ->
                val rule = RuleCodec.decode(p)
                val occurrences = rule.triggerInstances().mapNotNull { t -> t.component?.let { it.key to t.id } } +
                    (rule.actions + rule.conditions).mapNotNull { n -> n.component?.let { it.key to n.id } }
                occurrences.groupBy({ it.first }, { it.second }).forEach { (ref, instances) ->
                    w.put("c/use/${hex(ref)}/${hex(id)}", Wire.json.encodeToString(CapabilityUsage(id, rule.name, instances)).toByteArray())
                }
            }
        }
    }
    fun query(store: RuleStore, q: CapabilityQuery): CapabilityPage = store.backupSource.read { r ->
        require(q.limit in 1..100 && q.text.length <= 128 && q.category.length <= 64 && q.origin in setOf("ALL", "BUILTIN", "CUSTOM"))
        require(q.ids == null || q.ids!!.size <= 200)
        val generation = r.get("m/generation")?.toString(Charsets.UTF_8)?.toLong() ?: 0
        val queryHash = MessageDigest.getInstance("SHA-256").digest(Wire.json.encodeToString(q.copy(cursor = "")).toByteArray()).joinToString("") { "%02x".format(it) }
        val cursor = q.cursor.takeIf { it.isNotEmpty() }?.let { Wire.json.decodeFromString<CapabilityCursor>(String(Base64.getUrlDecoder().decode(it))) }
        if(cursor != null && (cursor.generation != generation || cursor.query != queryHash)) throw StoreException("stale_cursor")
        val rows = ArrayList<Pair<String, CapabilityCard>>(q.limit + 1)
        fun match(c: CapabilityCard) = (q.kind == null || c.kind == q.kind) && (q.category.isEmpty() || c.category == q.category) &&
            (q.ids == null || c.id in q.ids!!) && c.archived == q.archived && SearchIndex.fold(text(c)).contains(SearchIndex.fold(q.text))
        val position = cursor?.position.orEmpty()
        if(q.origin != "CUSTOM" && !q.archived && !position.startsWith("C:")) {
            BuiltinCapabilities.definitions.map { it.card() }.sortedBy { sort(it) }.forEach { card ->
                val key = "B:${sort(card)}"
                if(key > position && match(card) && rows.size <= q.limit) rows += key to card
            }
        }
        if(rows.size <= q.limit && q.origin != "BUILTIN") {
            val term = SearchIndex.query(q.text).minByOrNull { r.get("c/count/$it")?.toString(Charsets.UTF_8)?.toLong() ?: 0L }
            val prefix = if(q.archived) "c/archive/" else if(term != null) "c/term/$term/" else "c/list/${q.kind?.name ?: "*"}/${if(q.category.isBlank()) "*" else hex(q.category)}/"
            var after = position.takeIf { it.startsWith("C:") }?.removePrefix("C:").orEmpty()
            while(rows.size <= q.limit) {
                val batch = r.scan(prefix, after, 100)
                if(batch.isEmpty()) break
                for((key, value) in batch) {
                    after = key
                    val c = r.get(cardKey(value.toString(Charsets.UTF_8)))?.let { Wire.json.decodeFromString<CapabilityCard>(it.toString(Charsets.UTF_8)) } ?: continue
                    if(match(c)) rows += "C:$key" to c
                    if(rows.size > q.limit) break
                }
                if(batch.size < 100) break
            }
        }
        val more = rows.size > q.limit
        val page = rows.take(q.limit)
        val next = if(more) Base64.getUrlEncoder().withoutPadding().encodeToString(Wire.json.encodeToString(CapabilityCursor(generation, queryHash, page.last().first)).toByteArray()) else ""
        CapabilityPage(page.map { it.second }, next, generation)
    }
    fun usage(store: RuleStore, ref: CapabilityRef, after: String = ""): List<CapabilityUsage> = store.backupSource.read { r ->
        val prefix = "c/use/${hex(ref.key)}/"
        r.scan(prefix, if(after.isEmpty()) "" else prefix + hex(after), 100)
            .map { Wire.json.decodeFromString<CapabilityUsage>(it.second.toString(Charsets.UTF_8)) }
    }
}
