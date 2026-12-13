package com.hewei.hukori.runtime

import com.hewei.hukori.model.InstalledApplication
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class InstalledApplicationCatalogTest {
    private fun entry(pkg: String, module: Boolean = false) = InstalledApplicationCatalog.Entry(
        InstalledApplication(pkg, pkg, false, module, 10), pkg, "$pkg.apk")
    private class Source : InstalledApplicationCatalog.Source {
        val rows = java.util.concurrent.ConcurrentHashMap<String, InstalledApplicationCatalog.Entry>()
        val loads = AtomicInteger()
        val finds = AtomicInteger()
        val scans = AtomicInteger()
        var failure: Throwable? = null
        var scanGate: (() -> Unit)? = null
        override fun load(): List<InstalledApplicationCatalog.Entry> { loads.incrementAndGet(); failure?.let { throw it }; return rows.values.toList() }
        override fun find(packageName: String): InstalledApplicationCatalog.Entry? { finds.incrementAndGet(); failure?.let { throw it }; return rows[packageName] }
        override fun modernModule(entry: InstalledApplicationCatalog.Entry): Boolean { scans.incrementAndGet(); scanGate?.invoke(); return entry.application.packageName == "modern.module" }
    }
    @Test fun packageEventsUpdateOneEntryAndWarmReadsDoNotQueryTheSource() {
        val source = Source().apply { rows["app.one"] = entry("app.one") }
        InstalledApplicationCatalog(source).use { catalog ->
            assertEquals(listOf("app.one"), catalog.snapshot().entries.map { it.application.packageName })
            repeat(10) { catalog.snapshot() }
            assertEquals(1, source.loads.get())
            source.rows["app.two"] = entry("app.two")
            catalog.packageChanged("app.two")
            assertEquals(2, catalog.snapshot().entries.size)
            source.rows.remove("app.one")
            catalog.packageChanged("app.one")
            assertEquals(listOf("app.two"), catalog.snapshot().entries.map { it.application.packageName })
            assertEquals(1, source.loads.get()); assertEquals(2, source.finds.get())
            assertEquals(0, source.scans.get())
        }
    }
    @Test fun baseResultsRemainUsableWhileModernDetectionRunsAndBothFormatsSurvive() {
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        val source = Source().apply {
            rows["legacy.module"] = entry("legacy.module", true)
            rows["modern.module"] = entry("modern.module")
            scanGate = { started.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        }
        val catalog = InstalledApplicationCatalog(source)
        try {
            catalog.requestModules()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val base = catalog.snapshots.value
            assertTrue(base.ready); assertFalse(base.modulesReady)
            assertEquals(2, base.entries.size)
            // A base-only caller must not block behind an unrelated APK scan.
            val baseCall = java.util.concurrent.CompletableFuture.supplyAsync { catalog.snapshot(false) }
            assertEquals(2, baseCall.get(1, TimeUnit.SECONDS).entries.size)
            release.countDown()
            val complete = catalog.snapshot(true)
            assertTrue(complete.modulesReady)
            assertEquals(2, complete.entries.count { it.application.isXposedModule })
            assertEquals(1, source.scans.get()) // legacy metadata needs no ZIP read
            catalog.snapshot(true)
            assertEquals(1, source.scans.get())
        } finally { release.countDown(); catalog.close() }
    }
    @Test fun sourceFailureIsNotPublishedAsAnUninstallAndCloseRejectsLateUse() {
        val source = Source().apply { rows["app.one"] = entry("app.one") }
        val catalog = InstalledApplicationCatalog(source)
        catalog.snapshot()
        source.failure = IllegalStateException("binder unavailable")
        catalog.packageChanged("app.one")
        assertThrows(IllegalStateException::class.java) { catalog.snapshot() }
        assertFalse(catalog.snapshots.value.ready)
        assertEquals("app.one", catalog.snapshots.value.entries.single().application.packageName)
        source.failure = null
        catalog.refresh()
        assertTrue(catalog.snapshot().ready)
        catalog.close()
        catalog.packageChanged("late.event"); catalog.refresh()
        assertThrows(IllegalStateException::class.java) { catalog.snapshot() }
        catalog.close()
    }
    @Test(timeout = 15_000) fun requestDuringFailureNotificationStillCompletes() {
        val source = Source().apply { failure = IllegalStateException("registration failed") }
        val notificationEntered = CountDownLatch(1)
        val releaseNotification = CountDownLatch(1)
        val requestQueued = CountDownLatch(1)
        val firstNotification = java.util.concurrent.atomic.AtomicBoolean(true)
        val caller = java.util.concurrent.Executors.newSingleThreadExecutor()
        val catalog = InstalledApplicationCatalog(source) { snapshot ->
            if (snapshot.failure != null && firstNotification.compareAndSet(true, false)) {
                notificationEntered.countDown()
                check(releaseNotification.await(5, TimeUnit.SECONDS))
            }
        }
        // Observe only the enqueue boundary, so this tests the actual request/worker handoff
        // without timing sleeps or adding a test callback to the production hot path.
        val trackedRequests = object : ArrayList<Any>() {
            override fun add(element: Any): Boolean = super.add(element).also { requestQueued.countDown() }
        }
        val requests = catalog.javaClass.getDeclaredField("requests").apply { isAccessible = true }
        requests.set(catalog, trackedRequests)
        try {
            catalog.prewarm()
            assertTrue(notificationEntered.await(5, TimeUnit.SECONDS))
            val retry = caller.submit<Throwable?> { runCatching { catalog.snapshot() }.exceptionOrNull() }
            assertTrue(requestQueued.await(5, TimeUnit.SECONDS))
            releaseNotification.countDown()
            assertEquals("registration failed", retry.get(5, TimeUnit.SECONDS)?.message)
            assertEquals(2, source.loads.get())
        } finally {
            releaseNotification.countDown()
            catalog.close()
            caller.shutdown()
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun consumerFailureDoesNotStrandDirectoryRequests() {
        val source=Source().apply { rows["app.one"]=entry("app.one") }
        val reported=CountDownLatch(1)
        InstalledApplicationCatalog(source) { reported.countDown();error("consumer failed") }.use { catalog ->
            assertTrue(catalog.snapshot().ready)
            assertTrue(reported.await(5,TimeUnit.SECONDS))
            source.rows["app.two"]=entry("app.two")
            catalog.packageChanged("app.two")
            assertEquals(2,catalog.snapshot().entries.size)
        }
    }
    @Test fun anEventDuringTheFirstReadCannotBeOverwrittenByItsOldRows() {
        val started=CountDownLatch(1);val release=CountDownLatch(1)
        val source=object:InstalledApplicationCatalog.Source {
            override fun load():List<InstalledApplicationCatalog.Entry> {
                started.countDown();check(release.await(5,TimeUnit.SECONDS))
                return listOf(entry("old.app"))
            }
            override fun find(packageName:String)=null
            override fun modernModule(entry:InstalledApplicationCatalog.Entry)=false
        }
        val catalog=InstalledApplicationCatalog(source)
        try {
            catalog.prewarm();assertTrue(started.await(5,TimeUnit.SECONDS))
            catalog.packageChanged("old.app");release.countDown()
            assertTrue(catalog.snapshot().entries.isEmpty())
        } finally {release.countDown();catalog.close()}
    }

    @Test fun preparationDoesNotWaitForInitialLoadOrModernScanAndInvalidatesPendingEvents() {
        val loadStarted=CountDownLatch(1);val loadRelease=CountDownLatch(1)
        val scanStarted=CountDownLatch(1);val scanRelease=CountDownLatch(1)
        val findStarted=CountDownLatch(1);val findRelease=CountDownLatch(1)
        val source=object:InstalledApplicationCatalog.Source {
            override fun load():List<InstalledApplicationCatalog.Entry> {
                loadStarted.countDown();check(loadRelease.await(5,TimeUnit.SECONDS))
                return listOf(entry("modern.module"))
            }
            override fun find(packageName:String):InstalledApplicationCatalog.Entry? {
                findStarted.countDown();check(findRelease.await(5,TimeUnit.SECONDS));return null
            }
            override fun modernModule(entry:InstalledApplicationCatalog.Entry):Boolean {
                scanStarted.countDown();check(scanRelease.await(5,TimeUnit.SECONDS));return true
            }
        }
        val catalog=InstalledApplicationCatalog(source)
        try {
            assertFalse(catalog.preparedSnapshot(true).ready)
            assertTrue(loadStarted.await(5,TimeUnit.SECONDS))
            assertFalse(catalog.preparedSnapshot(true).ready)
            loadRelease.countDown();assertTrue(scanStarted.await(5,TimeUnit.SECONDS))
            val base=catalog.preparedSnapshot(true)
            assertTrue(base.ready);assertFalse(base.modulesReady)
            scanRelease.countDown();assertTrue(catalog.snapshot(true).modulesReady)
            catalog.packageChanged("modern.module")
            assertTrue(findStarted.await(5,TimeUnit.SECONDS))
            assertFalse(catalog.preparedSnapshot(true).ready)
            findRelease.countDown();assertTrue(catalog.snapshot(true).entries.isEmpty())
        } finally {loadRelease.countDown();scanRelease.countDown();findRelease.countDown();catalog.close()}
    }
    @Test fun moduleFailureKeepsOrdinaryPresetsAndNotificationsDoNotRetryTheFailedSource() {
        val failed=CountDownLatch(1)
        val source=Source().apply {
            rows["ordinary.app"]=entry("ordinary.app")
            scanGate={error("APK unreadable")}
        }
        val catalog=InstalledApplicationCatalog(source) { if(it.failure!=null) failed.countDown() }
        try {
            catalog.preparedSnapshot(true)
            assertTrue(failed.await(5,TimeUnit.SECONDS))
            repeat(5) {
                val result=catalog.preparedSnapshot(true)
                assertTrue(result.ready);assertFalse(result.modulesReady)
                assertEquals("ordinary.app",result.entries.single().application.packageName)
                assertEquals("APK unreadable",result.failure?.message)
            }
        } finally {catalog.close()}
        assertEquals(1,source.loads.get());assertEquals(1,source.scans.get())
    }

    @Test fun timedOutCloseRetainsTheOwnerUntilItsBlockedWorkerActuallyExits() {
        val started=CountDownLatch(1);val release=CountDownLatch(1)
        val delivered=AtomicInteger()
        val source=object:InstalledApplicationCatalog.Source {
            override fun load():List<InstalledApplicationCatalog.Entry> {
                started.countDown();check(release.await(8,TimeUnit.SECONDS));return listOf(entry("owned.app"))
            }
            override fun find(packageName:String)=entry(packageName)
            override fun modernModule(entry:InstalledApplicationCatalog.Entry)=false
        }
        val catalog=InstalledApplicationCatalog(source) { delivered.incrementAndGet() }
        try {
            catalog.prewarm();assertTrue(started.await(5,TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) {catalog.close()}
            assertThrows(IllegalStateException::class.java) {catalog.preparedSnapshot()}
            catalog.packageChanged("late.app")
            release.countDown();catalog.close()
            assertFalse(catalog.snapshots.value.ready)
            assertEquals(0,delivered.get())
        } finally {release.countDown();catalog.close()}
    }

}
