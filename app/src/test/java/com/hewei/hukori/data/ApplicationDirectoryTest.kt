package com.hewei.hukori.data

import android.app.Application
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.hewei.hukori.ipc.ApplicationDirectoryWire
import com.hewei.hukori.ipc.IHukoriApplicationDirectory
import com.hewei.hukori.ipc.IHukoriDirectoryObserver
import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.model.ApplicationProfileKey
import com.hewei.hukori.model.InstalledApplication
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ApplicationDirectoryTest {
    private val profile = ApplicationDirectoryWire.Profile(0, ApplicationProfileKey("a".repeat(32), 0))

    private inner class Endpoint(private val label: String = "Current") : IHukoriApplicationDirectory.Stub() {
        val profileReads = AtomicInteger()
        val pageReads = AtomicInteger()
        val failScope = AtomicBoolean()
        val stale = AtomicBoolean()
        var beforePage: () -> Unit = {}
        var extraProfiles: List<ApplicationDirectoryWire.Profile> = emptyList()
        val modulesAlreadyReady = AtomicBoolean()
        val lastOwnerModulesRequest = AtomicBoolean()
        lateinit var observer: IHukoriDirectoryObserver
        override fun profiles(): Bundle {
            profileReads.incrementAndGet()
            check(!failScope.get()) { "owned scope failure" }
            return ApplicationDirectoryWire.profiles(profile, listOf(profile) + extraProfiles)
        }
        override fun page(serial: Long, revision: Long, offset: Int, query: String, modules: Boolean): Bundle {
            pageReads.incrementAndGet()
            beforePage()
            if (stale.get()) return Bundle().apply { putBoolean("stale", true) }
            val requestedProfile = (listOf(profile) + extraProfiles).single { it.serial == serial }
            if (requestedProfile == profile) lastOwnerModulesRequest.set(modules)
            val rows = listOf(InstalledApplication("example.app", label, false, userId = requestedProfile.userId))
            return ApplicationDirectoryWire.page(requestedProfile, 1, offset, rows, modules || modulesAlreadyReady.get())
        }
        override fun components(serial: Long, revision: Long, pkg: String, kind: Int, offset: Int): Bundle = error("unused")
        override fun icon(serial: Long, revision: Long, pkg: String): ByteArray = error("unused")
        override fun close() = Unit
        fun runtime(): IHukoriRuntime {
            val binder = Binder()
            return Proxy.newProxyInstance(IHukoriRuntime::class.java.classLoader, arrayOf(IHukoriRuntime::class.java)) { _, method, args ->
                when (method.name) {
                    "getProtocolVersion" -> Protocol.RUNTIME_VERSION
                    "openApplicationDirectory" -> {
                        observer = args!![0] as IHukoriDirectoryObserver
                        this
                    }
                    "asBinder" -> binder
                    else -> error("Unexpected runtime call: ${method.name}")
                }
            } as IHukoriRuntime
        }
    }

    @Test fun moduleRequestReusesCompleteSnapshotAndStillRefreshesOnInvalidation() = runBlocking {
        val other = ApplicationDirectoryWire.Profile(10, ApplicationProfileKey("a".repeat(32), 10))
        val directory = ApplicationDirectory(0)
        val endpoint = Endpoint().apply {
            extraProfiles = listOf(other)
            modulesAlreadyReady.set(true)
        }
        val connection = directory.connection()
        connection.activate()
        try {
            connection.attach(endpoint.runtime())
            val warm = withTimeout(5000) { directory.snapshots.first { it.ready && it.modulesReady } }
            assertFalse(endpoint.lastOwnerModulesRequest.get())
            directory.request(modules = true)
            // This second slot is serviced by the same worker after any owner refresh.
            // Waiting for it provides a deterministic barrier without a timer/sleep.
            withTimeout(5000) { directory.view(other, modules = false).first { it.ready } }
            assertEquals("A complete owner snapshot must not be fetched again", 2, endpoint.pageReads.get())
            assertSame(warm, directory.snapshots.value)

            endpoint.modulesAlreadyReady.set(false)
            ShadowBinder.setCallingUid(Process.SYSTEM_UID)
            try { endpoint.observer.onInvalidated(profile.serial) } finally { ShadowBinder.reset() }
            val refreshed = withTimeout(5000) {
                directory.snapshots.first { it !== warm && it.ready && it.modulesReady }
            }
            assertTrue("Module interest must survive reuse and invalidation", endpoint.lastOwnerModulesRequest.get())
            assertEquals(3, endpoint.pageReads.get())
            assertEquals("Current", refreshed.entries.single().application.label)
        } finally { connection.release(); directory.close() }
    }

    @Test fun repeatedStalePagesStopAndExplicitEntryRecoversWithoutDiscardingWarmCache() = runBlocking {
        val directory = ApplicationDirectory(0)
        val endpoint = Endpoint().apply { stale.set(true) }
        val connection = directory.connection()
        connection.activate()
        try {
            connection.attach(endpoint.runtime())
            withTimeout(5000) { directory.snapshots.first { it.failure != null } }
            assertEquals(2, endpoint.pageReads.get())
            endpoint.stale.set(false)
            directory.request()
            val recovered = withTimeout(5000) { directory.snapshots.first { it.ready } }
            assertEquals("Current", recovered.entries.single().application.label)
            assertEquals(3, endpoint.pageReads.get())
            directory.request()
            assertSame(recovered, directory.snapshots.value)
            assertEquals(3, endpoint.pageReads.get())
        } finally { connection.release(); directory.close() }
    }

    @Test fun failedRosterCanBeRetriedOnExplicitEntry() = runBlocking {
        val directory = ApplicationDirectory(0)
        val endpoint = Endpoint().apply { failScope.set(true) }
        val connection = directory.connection()
        connection.activate()
        try {
            connection.attach(endpoint.runtime())
            withTimeout(5000) { directory.snapshots.first { it.failure != null } }
            assertNull(directory.profiles.value)
            assertEquals(1, endpoint.profileReads.get())
            endpoint.failScope.set(false)
            directory.request(modules = true)
            val recovered = withTimeout(5000) { directory.snapshots.first { it.ready } }
            assertTrue(recovered.modulesReady)
            assertEquals(profile, directory.profiles.value?.owner)
            assertEquals(2, endpoint.profileReads.get())
        } finally { connection.release(); directory.close() }
    }

    @Test fun lateReplyFromReplacedConnectionCannotPublishIntoNewSnapshot() = runBlocking {
        val directory = ApplicationDirectory(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val oldEndpoint = Endpoint("Old").apply {
            beforePage = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        }
        val old = directory.connection()
        val current = directory.connection()
        old.activate()
        try {
            old.attach(oldEndpoint.runtime())
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            current.activate()
            current.attach(Endpoint("New").runtime())
            val snapshot = withTimeout(5000) { directory.snapshots.first { it.ready } }
            release.countDown()
            old.release()
            assertSame(snapshot, directory.snapshots.value)
            assertEquals("New", snapshot.entries.single().application.label)
        } finally { release.countDown(); old.release(); current.release(); directory.close() }
    }
}
