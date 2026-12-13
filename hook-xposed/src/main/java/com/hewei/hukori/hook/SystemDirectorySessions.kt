package com.hewei.hukori.hook

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import com.hewei.hukori.ipc.ApplicationDirectoryWire
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.ipc.IHukoriApplicationDirectory
import com.hewei.hukori.ipc.IHukoriDirectoryObserver
import com.hewei.hukori.store.SearchIndex

/** Sessions expose directory rows only. The opener's UID stays bound even if its Binder is passed on. */
internal class SystemDirectorySessions(
    private val profiles: SystemDirectoryProfiles,
    private val directory: SystemApplicationDirectory,
    private val gate: GenerationGate,
    private val activeUser: () -> Int,
) : AutoCloseable {
    private data class ComponentKey(val profile: ApplicationDirectoryWire.Profile, val revision: Long,
        val pkg: String, val kind: ApplicationDirectoryWire.ComponentKind)

    private data class Watch(val serial: Long, var publication: Long = ApplicationDirectoryWire.FIRST)
    private val sessions = LinkedHashSet<Session>()
    private var closed = false

    fun open(uid: Int, user: Int, observer: IHukoriDirectoryObserver): IHukoriApplicationDirectory {
        val session = Session(uid, user, observer)
        synchronized(sessions) {
            check(!closed && user == activeUser() && sessions.size < 8) { "应用目录连接不可用" }
            observer.asBinder().linkToDeath(session, 0)
            sessions.add(session)
        }
        return session
    }

    fun invalidate(userId: Int? = null, publication: Long? = null) {
        val listeners = synchronized(sessions) { sessions.toList() }
        listeners.forEach { it.invalidate(userId, publication) }
    }

    private inner class Session(val uid: Int, val user: Int, val observer: IHukoriDirectoryObserver) :
        IHukoriApplicationDirectory.Stub(), IBinder.DeathRecipient {
        @Volatile private var lastComponents: Pair<ComponentKey, List<String>>? = null
        private val scopeEpoch = java.util.concurrent.atomic.AtomicLong()
        @Volatile private var roster: ApplicationDirectoryWire.Scope? = null
        private val watched = mutableMapOf<Int, Watch>()

        private fun checkCurrent() {
            check(synchronized(sessions) { !closed && this in sessions } && user == activeUser()) { "应用目录连接已切换" }
        }

        private fun <T> read(block: () -> T): T {
            check(Binder.getCallingUid() == uid) { "应用目录调用者不匹配" }
            return gate.withLease {
                checkCurrent()
                val identity = Binder.clearCallingIdentity()
                try { block().also { checkCurrent() } } finally { Binder.restoreCallingIdentity(identity) }
            }
        }

        override fun profiles(): Bundle = read {
            val epoch = scopeEpoch.get()
            val scope = profiles.scope(user, uid)
            synchronized(this) {
                check(epoch == scopeEpoch.get()) { "应用资料范围已变更" }
                roster = scope
            }
            ApplicationDirectoryWire.profiles(scope.owner, scope.profiles)
        }

        override fun page(userSerial: Long, expectedRevision: Long, offset: Int, query: String, modules: Boolean): Bundle = read {
            require(userSerial >= 0 && offset >= 0 && query.length <= ApplicationDirectoryWire.MAX_QUERY)
            require(expectedRevision >= 0 || expectedRevision == ApplicationDirectoryWire.FIRST && offset == 0)
            val epoch = scopeEpoch.get()
            val profile = checkedProfile(userSerial)
            val watch = synchronized(this) {
                check(epoch == scopeEpoch.get()) { "资料范围已变更" }
                watched.getOrPut(profile.userId) { Watch(profile.serial) }
            }
            val snapshot = directory.indexedSnapshot(profile.userId, ::checkCurrent, modules)
            val revision = snapshot.rows.publicationId
            synchronized(this) {
                if (watched[profile.userId] !== watch || epoch != scopeEpoch.get()) return@read stalePage()
                if (watch.publication > revision) return@read stalePage()
                watch.publication = revision
            }
            val result = if (expectedRevision >= 0 && expectedRevision != revision) {
                stalePage()
            } else {
                if (query.isEmpty()) ApplicationDirectoryWire.page(profile, revision, offset, snapshot.rows.applications, snapshot.modulesReady)
                else {
                    val matches = snapshot.search(SearchIndex.fold(query))
                    ApplicationDirectoryWire.page(profile, revision, offset, matches.size, snapshot.modulesReady) { matches[it].application }
                }
            }
            check(epoch == scopeEpoch.get() && profiles.isCurrent(user, uid, profile)) { "所选用户的目录已失效" }
            if (synchronized(this) { watched[profile.userId] !== watch || watch.publication != revision } ||
                !directory.isPublished(profile.userId, snapshot)) stalePage() else result
        }

        private fun stalePage() = Bundle().apply { putBoolean("stale", true) }

        override fun components(userSerial: Long, expectedRevision: Long, packageName: String, kind: Int, offset: Int): Bundle = read {
            require(expectedRevision >= 0 && offset in 0..ApplicationDirectoryWire.MAX_COMPONENT_ROWS)
            require(com.hewei.hukori.model.ApplicationActions.validPackage(packageName)) { "无效的组件所属包" }
            val type = ApplicationDirectoryWire.ComponentKind.entries.single { it.code == kind }
            val epoch = scopeEpoch.get()
            val profile = checkedProfile(userSerial)
            val prepared = directory.preparedSnapshot(profile.userId, false)
            val snapshot = prepared.snapshot
            check(snapshot.ready && snapshot.rows.publicationId == expectedRevision && packageName in snapshot.rows.byPackage) { "应用目录已变更" }
            val key = ComponentKey(profile, expectedRevision, packageName, type)
            val names = lastComponents?.takeIf { it.first == key }?.second ?: directory.componentNames(profile.userId, packageName, type)
            val page = ApplicationDirectoryWire.componentPage(expectedRevision, offset, names)
            check(prepared.isCurrent() && profiles.isCurrent(user, uid, profile)) { "应用资料或组件已变更" }
            synchronized(this) {
                check(epoch == scopeEpoch.get()) { "应用资料已变更" }
                lastComponents = key to names
            }
            page
        }

        override fun icon(userSerial: Long, expectedRevision: Long, packageName: String): ByteArray = read {
            require(expectedRevision >= 0 && com.hewei.hukori.model.ApplicationActions.validPackage(packageName))
            val epoch = scopeEpoch.get()
            val profile = checkedProfile(userSerial)
            val publication = directory.preparedSnapshot(profile.userId, false)
            val rows = publication.snapshot
            check(rows.ready && rows.rows.publicationId == expectedRevision && packageName in rows.rows.byPackage) { "应用目录已变更" }
            val bytes = directory.icon(profile.userId, packageName)
            check(epoch == scopeEpoch.get() && publication.isCurrent() && profiles.isCurrent(user, uid, profile)) { "应用图标所属资料已变更" }
            bytes
        }

        private fun checkedProfile(serial: Long): ApplicationDirectoryWire.Profile {
            val profile = roster?.profiles?.singleOrNull { it.serial == serial } ?: error("所选用户的目录不可用")
            check(profiles.isCurrent(user, uid, profile)) { "所选用户的目录已失效" }
            return profile
        }

        fun invalidate(userId: Int?, publication: Long?) {
            val serial = synchronized(this) {
                if (userId == null) {
                    scopeEpoch.incrementAndGet()
                    roster = null
                    watched.clear()
                    lastComponents = null
                    ApplicationDirectoryWire.SCOPE_CHANGED
                } else {
                    val watch = watched[userId] ?: return
                    if (publication != null && (watch.publication < 0 || watch.publication >= publication)) return
                    watched.remove(userId)
                    if (lastComponents?.first?.profile?.userId == userId) lastComponents = null
                    watch.serial
                }
            }
            try { observer.onInvalidated(serial) } catch (_: android.os.DeadObjectException) { binderDied() }
            catch (_: android.os.RemoteException) { release() }
        }

        fun release() {
            lastComponents = null
            if (synchronized(sessions) { sessions.remove(this) }) {
                synchronized(this) { watched.clear(); roster = null }
                try { observer.asBinder().unlinkToDeath(this, 0) } catch (_: NoSuchElementException) { /* already unlinked */ }
            }
        }

        override fun close() { check(Binder.getCallingUid() == uid); release() }
        override fun binderDied() { release() }
    }

    override fun close() {
        val owned = synchronized(sessions) { closed = true; sessions.toList() }
        owned.forEach { it.release() }
    }
}
