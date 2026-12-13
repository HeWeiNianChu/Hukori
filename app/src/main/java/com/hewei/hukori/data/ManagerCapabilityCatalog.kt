package com.hewei.hukori.data

import com.hewei.hukori.model.*
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.store.StoreException
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.Base64

/** Builtin metadata belongs to the installed editor; custom components belong to the store. */
internal class ManagerCapabilityCatalog(
    private val remoteQuery: (CapabilityQuery) -> CapabilityPage,
) {
    private val builtins = BuiltinCapabilities.definitions.map { definition ->
        val card = definition.card()
        // The comparator can visit each card many times. Encode its stable ordering
        // key once; the temporary keys are discarded after construction.
        val key = "${SearchIndex.hex(SearchIndex.fold(card.name))}/${SearchIndex.hex(card.id)}"
        key to card
    }.sortedBy { it.first }.map { it.second }

    fun query(query: CapabilityQuery): CapabilityPage {
        require(query.limit in 1..100 && query.text.length <= 128 && query.category.length <= 64 &&
            query.origin in setOf("ALL", "BUILTIN", "CUSTOM"))
        val ids = query.ids
        require(ids == null || ids.size <= 200)
        // Keep the store's opaque cursor and archived/custom query contract intact.
        if (query.origin == "CUSTOM") return remoteQuery(query)
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(Wire.json.encodeToString(query.copy(cursor = "")).toByteArray())
            .joinToString("") { "%02x".format(it) }
        val cursor = query.cursor.takeIf { it.isNotEmpty() }?.let {
            Wire.json.decodeFromString<ManagerCatalogCursor>(String(Base64.getUrlDecoder().decode(it), Charsets.UTF_8))
        }
        if (cursor != null && cursor.query != hash) throw StoreException("stale_cursor")
        require(cursor == null || cursor.builtinOffset >= 0)
        // Read at most one bounded custom page, including when only builtin rows are returned,
        // so every page observes the backend generation without relying on a stale UI cache.
        val remote = remoteQuery(query.copy(origin = "CUSTOM", cursor = cursor?.customCursor.orEmpty()))
        if (cursor != null && cursor.generation != remote.generation) throw StoreException("stale_cursor")
        fun next(offset: Int = 0, custom: String? = null): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(Wire.json.encodeToString(
                ManagerCatalogCursor(remote.generation, hash, offset, custom)).toByteArray())
        if (cursor?.customCursor != null) {
            require(query.origin == "ALL")
            return remote.copy(next = remote.next.takeIf { it.isNotEmpty() }?.let { next(custom = it) }.orEmpty())
        }
        val text = SearchIndex.fold(query.text)
        val local = builtins.filter { card ->
            !query.archived && (query.kind == null || card.kind == query.kind) &&
                (query.category.isEmpty() || card.category == query.category) &&
                (ids == null || card.id in ids) &&
                SearchIndex.fold(listOf(card.name, card.description, card.category,
                    card.keywords.joinToString(" ")).joinToString("\n")).contains(text)
        }
        val offset = cursor?.builtinOffset ?: 0
        require(offset <= local.size)
        if (offset == local.size) return if (query.origin == "BUILTIN") CapabilityPage(generation = remote.generation)
            else remote.copy(next = remote.next.takeIf { it.isNotEmpty() }?.let { next(custom = it) }.orEmpty())
        val page = local.drop(offset).take(query.limit)
        val end = offset + page.size
        // End the builtin section at a page boundary. Never trim a custom page or translate
        // its cursor: doing so can skip components at the local/remote boundary.
        val following = when {
            end < local.size -> next(offset = end)
            query.origin == "ALL" && (remote.items.isNotEmpty() || remote.next.isNotEmpty()) -> next(custom = "")
            else -> ""
        }
        return CapabilityPage(page, following, remote.generation)
    }
}

@Serializable
private data class ManagerCatalogCursor(
    val generation: Long,
    val query: String,
    val builtinOffset: Int = 0,
    val customCursor: String? = null,
)
