package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class AppInfoReaderTest {
    private class Source : AppInfoSource {
        var enumerations = 0; var watches = 0; var closes = 0; var failWatch = false; var failClose = false
        var found = true; var front: String? = "test.app"; var beforeRead: () -> Unit = {}
        var rows = listOf(AppInfoCandidate("test.app", "Test", 0))
        var unavailable = false; var transientFailure = false
        val reads = mutableListOf<Pair<String, Set<AppInfoFieldGroup>>>()
        val listeners = mutableMapOf<Int, (String?) -> Unit>()
        override fun watch(userId: Int, invalidate: (String?) -> Unit): AutoCloseable? {
            watches++
            if(failWatch) return null
            listeners[userId] = invalidate
            return AutoCloseable { if(failClose) error("unregister failed"); listeners.remove(userId); closes++ }
        }
        override fun names(userId: Int, token: RunToken): List<AppInfoCandidate> { enumerations++; return rows }
        override fun foreground(userId: Int, displayId: Int, token: RunToken): String? { assertEquals(3, displayId); return front }
        override fun read(userId: Int, packageName: String, groups: Set<AppInfoFieldGroup>, displayId: Int, token: RunToken): AppInfoBatch {
            reads += packageName to groups; beforeRead()
            return AppInfoBatch(found, groups.associateWith { group ->
                val data = when(group) {
                    AppInfoFieldGroup.BASIC -> mapOf("packageName" to packageName, "appLabel" to "Test", "userId" to userId,
                        "uid" to (userId * 100000 + 10001), "versionCode" to 123L, "enabled" to true, "versionName" to if(unavailable) null else "1.2.3")
                    AppInfoFieldGroup.COMPONENTS -> mapOf("activities" to listOf(mapOf("name" to "test.app.Main")))
                    AppInfoFieldGroup.STATE -> mapOf("isRunning" to true, "isForeground" to (displayId == 3))
                    else -> group.keys.associateWith { "value" }
                }
                AppInfoGroupData(data, if(unavailable) mapOf("versionName" to "not declared") else emptyMap(), !transientFailure)
            })
        }
    }
    private fun spec(vararg groups: AppInfoFieldGroup) = AppInfoSpec(query = "test.app", groups = if(groups.isEmpty()) setOf(AppInfoFieldGroup.BASIC) else groups.toSet())
    @Test fun basicPackageReadNeverEnumeratesOrLoadsExpensiveFieldsAndCacheKeepsRealTypes() {
        val source = Source()
        AppInfoReader(source, 0).use { reader ->
            val one = reader.read(spec(), RunToken()); val two = reader.read(spec(), RunToken())
            assertEquals(one, two); assertEquals(0, source.enumerations); assertEquals(1, source.reads.size)
            assertEquals(setOf(AppInfoFieldGroup.BASIC), source.reads.single().second)
            assertEquals(123L, two["versionCode"]); assertEquals(true, two["enabled"]); assertEquals(10001, two["uid"])
            assertEquals(1, reader.retainedEntryCount())
        }
        assertEquals(1, source.closes); assertTrue(source.listeners.isEmpty())
    }
    @Test fun stableNullsAreCacheableButTransientFailuresAreNot() {
        val source = Source().apply { unavailable = true }
        AppInfoReader(source, 0).use { reader ->
            val data = reader.read(spec(), RunToken()); assertNull(data["versionName"])
            assertEquals("not declared", (data["unavailable"] as Map<*, *>)["versionName"])
            reader.read(spec(), RunToken()); assertEquals(1, source.reads.size)
            source.listeners.getValue(0)("test.app"); source.transientFailure = true
            reader.read(spec(), RunToken()); reader.read(spec(), RunToken()); assertEquals(3, source.reads.size)
        }
    }
    @Test fun optionalGroupsAreMergedOnceAndDynamicFieldsAreFresh() {
        val source = Source()
        AppInfoReader(source, 0).use { reader ->
            reader.read(spec(), RunToken())
            val rich = spec(AppInfoFieldGroup.BASIC, AppInfoFieldGroup.COMPONENTS, AppInfoFieldGroup.STATE).copy(displayId = "3")
            val one = reader.read(rich, RunToken()); assertEquals(true, one["isForeground"])
            assertEquals(setOf(AppInfoFieldGroup.COMPONENTS, AppInfoFieldGroup.STATE), source.reads[1].second)
            reader.read(rich.copy(displayId = "0"), RunToken())
            assertEquals(setOf(AppInfoFieldGroup.STATE), source.reads[2].second)
        }
    }
    @Test fun exactNamesAreAmbiguousRatherThanPickingFirstAndIndexInvalidatesOnEvents() {
        val source = Source().apply { rows = rows + AppInfoCandidate("another.app", "Test", 0) }
        AppInfoReader(source, 0).use { reader ->
            val query = spec().copy(target = AppInfoTarget.APP_NAME, query = "Test")
            val out = reader.read(query, RunToken())
            assertEquals("AMBIGUOUS", out["status"]); assertEquals(2, (out["candidates"] as List<*>).size)
            assertTrue(source.reads.isEmpty()); reader.read(query, RunToken()); assertEquals(1, source.enumerations)
            assertEquals("NOT_FOUND", reader.read(query.copy(query = "Tes"), RunToken())["status"])
            source.rows = source.rows.take(1); source.listeners.getValue(0)(null)
            assertEquals("FOUND", reader.read(query, RunToken())["status"]); assertEquals(2, source.enumerations)
        }
    }
    @Test fun packageInvalidationIsSelectiveAndUsersAreIsolated() {
        val source = Source()
        AppInfoReader(source, 0).use { reader ->
            reader.read(spec(), RunToken()); reader.read(spec().copy(query = "other.app"), RunToken())
            reader.read(spec().copy(userId = "10"), RunToken())
            source.listeners.getValue(0)("test.app")
            reader.read(spec().copy(query = "other.app"), RunToken()); reader.read(spec().copy(userId = "10"), RunToken())
            assertEquals(3, source.reads.size)
            reader.read(spec(), RunToken()); assertEquals(4, source.reads.size)
        }
    }
    @Test fun changeDuringReadCannotPublishAnOldCacheOrOldResult() {
        val source = Source()
        AppInfoReader(source, 0).use { reader ->
            source.beforeRead = { source.listeners.getValue(0)("test.app") }
            assertThrows(IllegalStateException::class.java) { reader.read(spec(), RunToken()) }
            assertEquals(0, reader.retainedEntryCount()); source.beforeRead = {}
            reader.read(spec(), RunToken()); assertEquals(2, source.reads.size)
        }
    }
    @Test fun noWatcherMeansNoCacheAndANewExplicitQueryCanRecover() {
        val source = Source().apply { failWatch = true }
        AppInfoReader(source, 0).use { reader ->
            reader.read(spec(), RunToken()); reader.read(spec(), RunToken())
            assertEquals(0, reader.retainedEntryCount()); assertEquals(2, source.reads.size)
            source.failWatch = false; reader.read(spec(), RunToken()); reader.read(spec(), RunToken())
            assertEquals(3, source.reads.size); assertEquals(3, source.watches)
        }
    }
    @Test fun foregroundAndMissingPackagesAreNotFabricated() {
        val source = Source()
        AppInfoReader(source, 0).use { reader ->
            val query = spec().copy(target = AppInfoTarget.FOREGROUND, displayId = "3")
            assertEquals("FOUND", reader.read(query, RunToken())["status"])
            source.front = null; assertEquals("NOT_FOUND", reader.read(query, RunToken())["status"])
            source.found = false
            assertEquals("NOT_FOUND", reader.read(spec().copy(query = "missing.app"), RunToken())["status"])
        }
    }
    @Test fun resultsAreDeeplyImmutableAndEntriesAreBounded() {
        val source = Source()
        AppInfoReader(source, 0, maxEntries = 2).use { reader ->
            val result = reader.read(spec(AppInfoFieldGroup.BASIC, AppInfoFieldGroup.COMPONENTS), RunToken())
            @Suppress("UNCHECKED_CAST") val mutable = result as MutableMap<String, Any?>
            assertThrows(UnsupportedOperationException::class.java) { mutable["enabled"] = false }
            @Suppress("UNCHECKED_CAST") val activity = (result["activities"] as List<Map<String, Any?>>).single() as MutableMap<String, Any?>
            assertThrows(UnsupportedOperationException::class.java) { activity["name"] = "tampered" }
            reader.read(spec().copy(query = "two.app"), RunToken()); reader.read(spec().copy(query = "three.app"), RunToken())
            assertEquals(2, reader.retainedEntryCount()); assertTrue(reader.retainedByteCount() <= 16 * 1024 * 1024)
            reader.read(spec(), RunToken()); assertEquals(4, source.reads.size)
        }
    }
    @Test fun failedUnregisterIsRetainedUntilExplicitCloseSucceedsAndCancelledQueriesDoNoWork() {
        val source = Source(); val reader = AppInfoReader(source, 0)
        val cancelled = RunToken().apply { cancelled = true }
        assertThrows(java.util.concurrent.CancellationException::class.java) { reader.read(spec(), cancelled) }
        assertEquals(0, source.watches)
        reader.read(spec(), RunToken()); source.failClose = true
        assertThrows(IllegalStateException::class.java) { reader.close() }; assertEquals(1, source.listeners.size)
        source.failClose = false; reader.close(); assertTrue(source.listeners.isEmpty()); assertEquals(1, source.closes)
    }
}
