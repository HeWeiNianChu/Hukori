package com.hewei.hukori.validation

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.os.UserManager
import com.hewei.hukori.data.ApplicationDirectory
import com.hewei.hukori.data.Repository
import com.hewei.hukori.ipc.ApplicationDirectoryWire
import com.hewei.hukori.ipc.IHukoriApplicationDirectory
import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.model.ApplicationProfileKey
import com.hewei.hukori.runtime.AndroidApplicationCatalog
import com.hewei.hukori.runtime.InstalledApplicationCatalog
import com.hewei.hukori.store.SearchIndex
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Local transport for owned editor tests. This is never evidence of system-directory authentication. */
internal class ApplicationDirectoryFixture private constructor(
    private val connection: ApplicationDirectory.Connection,
    private val endpoint: Endpoint,
) : AutoCloseable {
    private var released = false
    val profileKey: ApplicationProfileKey get() = endpoint.profile.key

    fun evidence(): JSONObject = JSONObject()
        .put("source", "owned-local-directory-fixture")
        .put("systemDirectoryVerified", false)
        .put("userId", endpoint.profile.userId)
        .put("userSerial", endpoint.profile.serial)
        .put("directory", endpoint.profile.key.directory)
        .put("rowCount", endpoint.rows.size)
        .put("profileReads", endpoint.profileReads.get())
        .put("pageReads", endpoint.pageReads.get())
        .put("endpointClosed", endpoint.closed.get())
        .put("connectionReleased", released)

    override fun close() {
        if (released) return
        connection.release()
        check(endpoint.closed.get()) { "Owned directory endpoint was not closed" }
        released = true
    }

    private class Endpoint(
        val profile: ApplicationDirectoryWire.Profile,
        val rows: List<InstalledApplicationCatalog.Entry>,
    ) : IHukoriApplicationDirectory.Stub() {
        val profileReads = AtomicInteger()
        val pageReads = AtomicInteger()
        val closed = AtomicBoolean()
        override fun profiles(): Bundle {
            check(!closed.get())
            profileReads.incrementAndGet()
            return ApplicationDirectoryWire.profiles(profile, listOf(profile))
        }
        override fun page(serial: Long, revision: Long, offset: Int, query: String, modules: Boolean): Bundle {
            check(!closed.get())
            require(serial == profile.serial && revision in setOf(ApplicationDirectoryWire.FIRST, REVISION))
            require(query.length <= ApplicationDirectoryWire.MAX_QUERY)
            pageReads.incrementAndGet()
            val filtered = if (query.isEmpty()) rows else rows.filter { SearchIndex.fold(query) in it.searchKey }
            return ApplicationDirectoryWire.page(profile, REVISION, offset, filtered.map { it.application }, modules)
        }
        override fun components(serial: Long, revision: Long, pkg: String, kind: Int, offset: Int): Bundle =
            error("Component discovery is outside the owned application-set fixture")
        override fun icon(serial: Long, revision: Long, pkg: String): ByteArray =
            error("Remote icons are outside the owned current-user fixture")
        override fun close() { closed.set(true) }
    }

    companion object {
        const val PACKAGE = "com.hewei.hukori.applicationsetshewei.editorcheck"
        val PACKAGES = setOf(PACKAGE, "com.hewei.hukori.miuixoverhaulhewei.editorcheck")
        private const val REVISION = 1L

        fun install(context: Context, repository: Repository): ApplicationDirectoryFixture {
            check(context.packageName in PACKAGES)
            check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) { "Debug fixture required" }
            check(repository.runtime.value == null) { "Do not replace a real runtime connection" }
            val session = Repository::class.java.getDeclaredField("runtimeSession").apply { isAccessible = true }
            check(session.get(repository) == null) { "Do not replace a real runtime session" }
            val field = Repository::class.java.getDeclaredField("applicationDirectory").apply { isAccessible = true }
            val directory = field.get(repository) as ApplicationDirectory
            val user = Process.myUid() / 100000
            val serial = context.getSystemService(UserManager::class.java).getSerialNumberForUser(Process.myUserHandle())
            check(serial >= 0)
            val profile = ApplicationDirectoryWire.Profile(user, ApplicationProfileKey(UUID.randomUUID().toString().replace("-", ""), serial))
            // Read once, close both receivers and the catalog worker before attaching the immutable fixture.
            val rows = AndroidApplicationCatalog(context, user, { SearchIndex.fold(it.label + " " + it.packageName) }).use {
                val snapshot = it.snapshot(includeModules = true)
                check(snapshot.ready && snapshot.modulesReady)
                snapshot.entries
            }
            check(rows.any { it.application.packageName == context.packageName })
            val endpoint = Endpoint(profile, rows)
            val connection = directory.connection()
            val fixture = ApplicationDirectoryFixture(connection, endpoint)
            val binder = Binder()
            val runtime = Proxy.newProxyInstance(IHukoriRuntime::class.java.classLoader, arrayOf(IHukoriRuntime::class.java)) { _, method, _ ->
                when (method.name) {
                    "getProtocolVersion" -> Protocol.APPLICATION_DIRECTORY_VERSION
                    "openApplicationDirectory" -> endpoint
                    "asBinder" -> binder
                    else -> error("Unexpected fixture runtime call: ${method.name}")
                }
            } as IHukoriRuntime
            try {
                connection.activate()
                connection.attach(runtime)
                runBlocking {
                    val snapshot = withTimeout(15_000) { directory.snapshots.first { it.ready || it.failure != null } }
                    snapshot.failure?.let { throw it }
                    check(snapshot.entries.size == rows.size)
                }
                return fixture
            } catch (error: Throwable) {
                try { fixture.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
    }
}
