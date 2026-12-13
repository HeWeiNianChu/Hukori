package com.hewei.hukori.data

import com.hewei.hukori.model.*
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.store.StoreException
import com.hewei.hukori.ui.CapabilityPickerCatalog
import com.hewei.hukori.ui.PICKER_ALL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ManagerCapabilityCatalogTest {
    /** A backend whose builtin registry predates time/toast. Custom cursors bind the whole query. */
    private class OldBackend(val custom: List<CapabilityCard> = emptyList()) {
        var generation = 7L
        val requests = mutableListOf<CapabilityQuery>()
        private val cursors = mutableMapOf<String, Pair<CapabilityQuery, Int>>()
        fun query(q: CapabilityQuery): CapabilityPage {
            requests += q
            val shape = q.copy(cursor = "")
            val offset = if (q.cursor.isEmpty()) 0 else {
                val saved = cursors.getValue(q.cursor)
                check(saved.first == shape) { "Custom query changed under opaque cursor" }
                saved.second
            }
            val oldBuiltins = BuiltinCapabilities.definitions.map { it.card() }
                .filterNot { it.provider in TimeTriggers.ids || it.provider == ToastCapability.SHOW }
            val rows = (if (q.origin == "CUSTOM") emptyList() else oldBuiltins) +
                (if (q.origin == "BUILTIN") emptyList() else custom)
            val matches = rows.filter { card ->
                (q.kind == null || q.kind == card.kind) && (q.category.isEmpty() || q.category == card.category) &&
                    (q.ids == null || card.id in q.ids!!) && card.archived == q.archived &&
                    SearchIndex.fold(listOf(card.name, card.description, card.category, card.keywords.joinToString(" "))
                        .joinToString("\n")).contains(SearchIndex.fold(q.text))
            }
            val end = offset + q.limit
            val next = if (end < matches.size) "opaque-${cursors.size}".also { cursors[it] = shape to end } else ""
            return CapabilityPage(matches.drop(offset).take(q.limit), next, generation)
        }
    }
    private fun collect(catalog: ManagerCapabilityCatalog, query: CapabilityQuery): List<CapabilityCard> {
        val result = mutableListOf<CapabilityCard>()
        var cursor = ""
        val seen = mutableSetOf<String>()
        do {
            assertTrue("Cursor repeated", seen.add(cursor))
            val page = catalog.query(query.copy(cursor = cursor))
            assertTrue(page.items.size <= query.limit)
            result += page.items
            cursor = page.next
        } while (cursor.isNotEmpty())
        return result
    }
    private fun custom(index: Int) = CapabilityCard("custom.$index", 2, CapabilityKind.ACTION,
        "自定义 $index", category = "测试", keywords = listOf("custom"))

    @Test fun newBuiltinEntriesReachTheActualPickerEvenWithAnOldBackend() = runBlocking<Unit> {
        val backend = OldBackend()
        assertTrue(backend.query(CapabilityQuery()).items.none { it.provider in TimeTriggers.ids || it.provider == ToastCapability.SHOW })
        backend.requests.clear()
        val catalog = ManagerCapabilityCatalog(backend::query)
        val picker = CapabilityPickerCatalog(catalog::query)
        val triggers = picker.load(CapabilityKind.TRIGGER, backend.generation)
        val actions = picker.load(CapabilityKind.ACTION, backend.generation)
        assertEquals(TimeTriggers.ids, triggers.groups(PICKER_ALL, "时间", emptyList())
            .flatMap { it.cards }.map { it.provider }.filter { it in TimeTriggers.ids }.toSet())
        assertEquals(ToastCapability.SHOW, actions.groups(PICKER_ALL, "吐司", emptyList()).single().cards.single().provider)
        assertTrue(backend.requests.all { it.origin == "CUSTOM" })
        for (definition in TimeTriggers.definitions + ToastCapability.definition) {
            val card = catalog.query(CapabilityQuery(ids = setOf(definition.id))).items.single()
            assertEquals(definition, BuiltinCapabilities.find(card.id, card.version))
        }
    }

    @Test fun builtinSearchKindsCategoriesFavoritesAndArchivesUseInstalledMetadata() {
        val catalog = ManagerCapabilityCatalog(OldBackend()::query)
        val timeIds = TimeTriggers.definitions.map { it.id }.toSet()
        assertEquals(timeIds, collect(catalog, CapabilityQuery(kind = CapabilityKind.TRIGGER, category = "时间", limit = 1)).map { it.id }.toSet())
        assertEquals(setOf(ToastCapability.definition.id), collect(catalog,
            CapabilityQuery(kind = CapabilityKind.ACTION, text = "吐司", origin = "BUILTIN")).map { it.id }.toSet())
        assertTrue(catalog.query(CapabilityQuery(kind = CapabilityKind.CONDITION, ids = timeIds)).items.isEmpty())
        assertTrue(catalog.query(CapabilityQuery(origin = "BUILTIN", archived = true)).items.isEmpty())
        assertEquals(setOf(timeIds.first()), catalog.query(CapabilityQuery(ids = setOf(timeIds.first(), "missing"))).items.map { it.id }.toSet())
    }

    @Test fun everyBuiltinAndCustomComponentSurvivesPaginationBoundaries() {
        val rows = (0..204).map(::custom)
        for (limit in listOf(1, 7, 100)) {
            val backend = OldBackend(rows)
            val catalog = ManagerCapabilityCatalog(backend::query)
            val all = collect(catalog, CapabilityQuery(limit = limit))
            // Offset cursors must preserve the previous ordering, including page
            // boundaries, when catalog construction changes its sorting strategy.
            val orderedBuiltins = BuiltinCapabilities.definitions.map { it.card() }
                .sortedBy { "${SearchIndex.hex(SearchIndex.fold(it.name))}/${SearchIndex.hex(it.id)}" }
            val localIds = orderedBuiltins.map { it.id }.toSet()
            assertEquals(orderedBuiltins + rows, all)
            assertEquals(localIds + rows.map { it.id }, all.map { it.id }.toSet())
            assertEquals(localIds.size + rows.size, all.size)
            assertEquals(rows, all.filterNot { it.builtin })
            assertTrue(all.take(localIds.size).all { it.builtin })
            assertTrue(backend.requests.all { it.origin == "CUSTOM" && it.limit == limit })
        }
    }

    @Test fun mixedCatalogSearchAndArchiveFiltersKeepCustomVersionsAndNoBuiltinDuplicates() {
        val toast = custom(0).copy(name = "自定义吐司", category = ToastCapability.definition.category)
        val archived = custom(1).copy(archived = true)
        val catalog = ManagerCapabilityCatalog(OldBackend(listOf(toast, archived))::query)
        assertEquals(setOf(toast.id, ToastCapability.definition.id),
            collect(catalog, CapabilityQuery(text = "吐司", limit = 1)).map { it.id }.toSet())
        assertEquals(listOf(archived), collect(catalog, CapabilityQuery(archived = true)))
        assertEquals(listOf(toast), collect(catalog, CapabilityQuery(text = "自定义吐司")))
    }

    @Test fun customOnlyQueriesPreserveServerPaginationVerbatim() {
        val backend = OldBackend((0..5).map(::custom))
        val catalog = ManagerCapabilityCatalog(backend::query)
        val first = catalog.query(CapabilityQuery(origin = "CUSTOM", limit = 2))
        assertTrue(first.next.startsWith("opaque-"))
        val secondQuery = CapabilityQuery(origin = "CUSTOM", limit = 2, cursor = first.next)
        assertEquals(listOf(custom(2), custom(3)), catalog.query(secondQuery).items)
        assertEquals(secondQuery, backend.requests.last())
    }

    @Test fun generationAndQueryChangesInvalidateBothLocalAndRemoteCursors() {
        val backend = OldBackend((0..2).map(::custom))
        val catalog = ManagerCapabilityCatalog(backend::query)
        val q = CapabilityQuery(limit = 1)
        val first = catalog.query(q)
        assertThrows(StoreException::class.java) { catalog.query(q.copy(cursor = first.next, text = "变更")) }
        backend.generation++
        assertThrows(StoreException::class.java) { catalog.query(q.copy(cursor = first.next)) }
        val remote = catalog.query(q.copy(text = "custom"))
        backend.generation++
        assertThrows(StoreException::class.java) { catalog.query(q.copy(text = "custom", cursor = remote.next)) }
    }

    @Test fun selectedNewBuiltinsStillRequireTheUpdatedRuntime() {
        val catalog = ManagerCapabilityCatalog(OldBackend()::query)
        for (definition in TimeTriggers.definitions + ToastCapability.definition) {
            val card = catalog.query(CapabilityQuery(ids = setOf(definition.id))).items.single()
            val selected = requireNotNull(BuiltinCapabilities.find(card.id, card.version))
            val rule = RuleDefinition(hook = null,
                triggers = selected.trigger?.let { listOf(TriggerInstance(spec = it)) }.orEmpty(),
                actions = listOfNotNull(selected.script))
            assertEquals(18, TriggerRuntimeRequirements.minimum(listOf(rule)) { ref -> requireNotNull(BuiltinCapabilities.find(ref.id, ref.version)) })
        }
    }
}
