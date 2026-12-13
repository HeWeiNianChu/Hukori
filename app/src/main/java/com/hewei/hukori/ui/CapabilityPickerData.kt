package com.hewei.hukori.ui

import com.hewei.hukori.model.*
import com.hewei.hukori.store.SearchIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

internal const val PICKER_ALL = "all"
internal const val PICKER_RECENT = "recent"
internal const val PICKER_FAVORITE = "favorite"
internal fun pickerCategoryKey(category: String) = "category:$category"
internal data class PickerGroup(val key: String, val title: String, val cards: List<CapabilityCard>)

internal fun pickerSearchFold(raw: String): String =
    SearchIndex.fold(raw).replace("-", "").replace("_", "")

internal fun pickerSearchTokens(raw: String): List<String> =
    raw.trim().split(Regex("\\s+")).map(::pickerSearchFold).filter(String::isNotEmpty)

/** Only metadata is cached. The selected immutable definition is resolved separately. */
internal class PickerCatalog(val generation: Long, cards: List<CapabilityCard>) {
    val cards = cards.distinctBy { it.id }
    val categories = this.cards.groupBy { it.category }.entries
        .sortedWith(compareBy({ builtinCategoryOrder.indexOf(it.key).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE },
            { SearchIndex.fold(it.key) }))
        .map { (category, items) -> PickerGroup(pickerCategoryKey(category), category.ifBlank { "其他" }, items) }
    private val searchable = this.cards.associate { card ->
        card.id to pickerSearchFold(
            listOf(card.name, card.description, card.category, card.provider, card.keywords.joinToString(" ")).joinToString(" "),
        )
    }

    private fun matches(card: CapabilityCard, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return true
        val haystack = searchable.getValue(card.id)
        return tokens.all { haystack.contains(it) }
    }

    fun totalMatches(text: String): Int {
        val tokens = pickerSearchTokens(text)
        if (tokens.isEmpty()) return cards.size
        return cards.count { matches(it, tokens) }
    }

    fun groups(filter: String, text: String, recent: Collection<String>, favorites: Collection<String> = emptyList()): List<PickerGroup> {
        val tokens = pickerSearchTokens(text)
        val byId by lazy { cards.associateBy { it.id } }
        val groups = when (filter) {
            PICKER_ALL -> categories
            PICKER_RECENT -> listOf(PickerGroup(PICKER_RECENT, "最近", recent.distinct().mapNotNull(byId::get)))
            PICKER_FAVORITE -> listOf(PickerGroup(PICKER_FAVORITE, "常用", favorites.distinct().mapNotNull(byId::get)))
            else -> categories.filter { it.key == filter }
        }
        return groups.map { group -> group.copy(cards = group.cards.filter { matches(it, tokens) }) }
            .filter { it.cards.isNotEmpty() }
    }

    private companion object {
        val builtinCategoryOrder = BuiltinCapabilities.definitions.map { it.category }.distinct()
    }
}

internal class CapabilityPickerCatalog(private val query: (CapabilityQuery) -> CapabilityPage) {
    private val mutex = Mutex()
    private val cache = ConcurrentHashMap<CapabilityKind, PickerCatalog>()

    fun cached(kind: CapabilityKind): PickerCatalog? = cache[kind]

    suspend fun load(kind: CapabilityKind, generation: Long): PickerCatalog = mutex.withLock {
        cache[kind]?.takeIf { it.generation == generation } ?: withContext(Dispatchers.IO) {
            val cards = mutableListOf<CapabilityCard>()
            var cursor = ""
            var snapshotGeneration: Long? = null
            val cursors = mutableSetOf<String>()
            do {
                currentCoroutineContext().ensureActive()
                check(cursors.add(cursor)) { "目录分页游标重复，请重试" }
                val page = query(CapabilityQuery(kind = kind, limit = 100, cursor = cursor))
                currentCoroutineContext().ensureActive()
                check(snapshotGeneration == null || snapshotGeneration == page.generation) { "目录已更新，请重试" }
                snapshotGeneration = page.generation
                cards += page.items.filter { it.kind == kind && !it.archived }
                cursor = page.next
            } while (cursor.isNotEmpty())
            PickerCatalog(requireNotNull(snapshotGeneration), cards).also { cache[kind] = it }
        }
    }
}

internal fun pickerRecent(id: String, previous: Collection<String>): List<String> =
    (listOf(id) + previous).distinct().take(200)

/** List affordances are presentation policy; the full metadata remains searchable and editable. */
private val selfExplanatoryPickerProviders = setOf(
    StateTriggers.WIFI, StateTriggers.BLUETOOTH, StateTriggers.LOCATION, StateTriggers.NFC,
    StateTriggers.HOTSPOT, StateTriggers.TORCH, StateTriggers.DARK, StateTriggers.AIRPLANE, StateTriggers.VPN,
)
internal fun pickerDescription(card: CapabilityCard): String? {
    if (card.builtin && card.provider in selfExplanatoryPickerProviders) return null
    return meaningfulPickerDescription(card)
}
internal fun meaningfulPickerDescription(card: CapabilityCard): String? {
    val description = card.description.trim()
    val normalized = SearchIndex.fold(description).trimEnd('。', '.', '!', '！', ':', '：')
    return description.takeUnless {
        normalized.isEmpty() || normalized in setOf("暂无说明", "暂无描述", "无说明", "无描述") ||
            normalized == SearchIndex.fold(card.name.trim()).trimEnd('。', '.', '!', '！', ':', '：')
    }
}
