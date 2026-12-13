@file:Suppress("UNUSED_PARAMETER")
package com.hewei.hukori.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.util.ArrayMap
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** In-memory, exclusively owned registrations. No real Context, service, registration or broadcast. */
class HukoriDirectReceiverArtTest {
    @Before fun requiresArt() { assumeTrue(System.getProperty("java.vm.name") == "Dalvik") }
    interface ReceiverEndpoint : IInterface
    class Endpoint : Binder(), ReceiverEndpoint { override fun asBinder(): IBinder = this }
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { error("Fixture must never receive a broadcast") }
    }
    class Loaded {
        @JvmField val mReceivers = ArrayMap<Context, ArrayMap<BroadcastReceiver, Dispatcher>>()
    }
    class OwnedContext(@JvmField val mPackageInfo: Loaded) : ContextWrapper(null)
    class Dispatcher(@JvmField val mContext: Context, @JvmField val mReceiver: BroadcastReceiver) {
        @JvmField val mIIntentReceiver = Endpoint()
        @JvmField var mRegistered = true
        @JvmField var mForgotten = false
    }
    private fun localType(name: String): Class<*> = when (name) {
        "android.app.LoadedApk" -> Loaded::class.java
        "android.app.ContextImpl" -> OwnedContext::class.java
        "android.app.LoadedApk\$ReceiverDispatcher" -> Dispatcher::class.java
        "android.content.IIntentReceiver\$Stub" -> Endpoint::class.java
        else -> throw ClassNotFoundException(name)
    }
    private class Local {
        val loaded = Loaded()
        val context = OwnedContext(loaded)
        val receiver = Receiver()
        val dispatcher = Dispatcher(context, receiver)
        init { loaded.mReceivers[context] = ArrayMap<BroadcastReceiver, Dispatcher>().apply { put(receiver, dispatcher) } }
    }
    class Service {
        @JvmField val mRegisteredReceivers: HashMap<IBinder, Registered> = LockedTable(this)
    }
    class LockedTable(private val owner: Any) : HashMap<IBinder, Registered>() {
        override fun get(key: IBinder): Registered? {
            check(Thread.holdsLock(owner)) { "AMS table accessed without its own monitor" }
            return super.get(key)
        }
        override val entries: MutableSet<MutableMap.MutableEntry<IBinder, Registered>>
            get() = error("Readiness must not enumerate AMS registrations")
    }
    class Registered(@JvmField val owner: Service, @JvmField val receiver: ReceiverEndpoint,
        @JvmField var uid: Int = 10001, @JvmField var pid: Int = 1234, @JvmField var userId: Int = 0) : ArrayList<Filter>()
    class Filter(@JvmField val receiverList: Registered) : IntentFilter(HukoriFloatingReply.ACTION) {
        @JvmField var owningUid = receiverList.uid
        @JvmField var owningUserId = receiverList.userId
        @JvmField var packageName = "com.android.systemui"
        @JvmField var requiredPermission: String? = HukoriFloatingReply.PERMISSION
    }
    private fun oldType(name: String): Class<*> = when (name) {
        "com.android.server.am.ActivityManagerService" -> Service::class.java
        "com.android.server.am.ReceiverList" -> Registered::class.java
        "com.android.server.am.BroadcastFilter" -> Filter::class.java
        "android.content.IIntentReceiver" -> ReceiverEndpoint::class.java
        else -> throw ClassNotFoundException(name)
    }
    class NewService {
        @JvmField var mBroadcastController = Controller(this)
    }
    class Controller(@JvmField val mService: NewService) {
        @JvmField val mRegisteredReceivers: HashMap<IBinder, NewRegistered> = NewLockedTable(mService)
    }
    class NewLockedTable(private val owner: Any) : HashMap<IBinder, NewRegistered>() {
        override fun get(key: IBinder): NewRegistered? {
            check(Thread.holdsLock(owner)) { "Migrated table must still use AMS monitor" }
            return super.get(key)
        }
    }
    class NewRegistered(@JvmField val owner: NewService, @JvmField val receiver: ReceiverEndpoint,
        @JvmField val uid: Int = 10001, @JvmField val pid: Int = 1234, @JvmField val userId: Int = -1) : ArrayList<NewFilter>()
    class NewFilter(@JvmField val receiverList: NewRegistered) : IntentFilter(HukoriFloatingReply.ACTION) {
        @JvmField val owningUid = receiverList.uid
        @JvmField val owningUserId = receiverList.userId
        @JvmField val packageName = "com.android.systemui"
        @JvmField val requiredPermission: String? = null
    }
    private fun newType(name: String): Class<*> = when (name) {
        "com.android.server.am.ActivityManagerService" -> NewService::class.java
        "com.android.server.am.BroadcastController" -> Controller::class.java
        "com.android.server.am.ReceiverList" -> NewRegistered::class.java
        "com.android.server.am.BroadcastFilter" -> NewFilter::class.java
        "android.content.IIntentReceiver" -> ReceiverEndpoint::class.java
        else -> throw ClassNotFoundException(name)
    }

    @Test fun localEntryBeforeServerRegistrationCannotProveReadinessAndRemovalRevokesIt() {
        val local = Local()
        val client = HukoriDirectReceiverRegistration(::localType)
        assertSame(local.loaded, client.packageInfo(ContextWrapper(local.context)))
        val snapshot = requireNotNull(client.find(local.loaded, local.receiver))
        val service = Service()
        val server = HukoriRegisteredReceivers(service, ::oldType)
        assertThrows(IllegalStateException::class.java) { server.ready(snapshot.token, 10001, 1234, 0) }
        val record = Registered(service, local.dispatcher.mIIntentReceiver)
        service.mRegisteredReceivers[snapshot.token] = record
        assertThrows(IllegalStateException::class.java) { server.ready(snapshot.token, 10001, 1234, 0) }
        record.add(Filter(record))
        server.ready(snapshot.token, 10001, 1234, 0)
        assertTrue(client.unchanged(local.loaded, local.receiver, snapshot))
        service.mRegisteredReceivers.remove(snapshot.token)
        assertThrows(IllegalStateException::class.java) { server.ready(snapshot.token, 10001, 1234, 0) }
        local.dispatcher.mForgotten = true
        assertThrows(IllegalStateException::class.java) { client.unchanged(local.loaded, local.receiver, snapshot) }
        local.loaded.mReceivers.clear()
        assertFalse(client.unchanged(local.loaded, local.receiver, snapshot))
    }

    @Test fun processUserOwnerPermissionAndIntentShapeMustAllMatch() {
        val endpoint = Endpoint()
        val service = Service()
        val record = Registered(service, endpoint)
        val filter = Filter(record)
        record.add(filter)
        service.mRegisteredReceivers[endpoint] = record
        val server = HukoriRegisteredReceivers(service, ::oldType)
        server.ready(endpoint, 10001, 1234, 0)
        for ((uid, pid, user) in listOf(Triple(10002, 1234, 0), Triple(10001, 4321, 0), Triple(10001, 1234, 10))) {
            assertThrows(IllegalStateException::class.java) { server.ready(endpoint, uid, pid, user) }
        }
        filter.packageName = "unrelated.package"
        assertThrows(IllegalStateException::class.java) { server.ready(endpoint, 10001, 1234, 0) }
        filter.packageName = "com.android.systemui"
        filter.requiredPermission = "unrelated.permission"
        assertThrows(IllegalStateException::class.java) { server.ready(endpoint, 10001, 1234, 0) }
        filter.requiredPermission = null
        server.ready(endpoint, 10001, 1234, 0)
        filter.addDataScheme("unexpected")
        assertThrows(IllegalStateException::class.java) { server.ready(endpoint, 10001, 1234, 0) }
        record.clear(); record.add(Filter(record))
        service.mRegisteredReceivers[endpoint] = Registered(Service(), endpoint).apply { add(Filter(this)) }
        assertThrows(IllegalStateException::class.java) { server.ready(endpoint, 10001, 1234, 0) }
        service.mRegisteredReceivers[endpoint] = Registered(service, Endpoint()).apply { add(Filter(this)) }
        assertThrows(IllegalStateException::class.java) { server.ready(endpoint, 10001, 1234, 0) }
        service.mRegisteredReceivers[endpoint] = record
        record.clear(); repeat(129) { record.add(Filter(record)) }
        assertThrows(IllegalArgumentException::class.java) { server.ready(endpoint, 10001, 1234, 0) }
    }

    @Test fun snapshotDoesNotSurviveReregistrationAndAmbiguousLocalOwnersAreRejected() {
        val local = Local()
        val client = HukoriDirectReceiverRegistration(::localType)
        val before = requireNotNull(client.find(local.loaded, local.receiver))
        local.loaded.mReceivers[local.context]!![local.receiver] = Dispatcher(local.context, local.receiver)
        assertFalse(client.unchanged(local.loaded, local.receiver, before))
        val other = OwnedContext(local.loaded)
        local.loaded.mReceivers[other] = ArrayMap<BroadcastReceiver, Dispatcher>().apply { put(local.receiver, Dispatcher(other, local.receiver)) }
        assertThrows(IllegalArgumentException::class.java) { client.find(local.loaded, local.receiver) }
        local.loaded.mReceivers.remove(other)
        val replacement = local.loaded.mReceivers[local.context]!![local.receiver]!!
        replacement.mRegistered = false
        assertThrows(IllegalStateException::class.java) { client.find(local.loaded, local.receiver) }
    }

    @Test fun migratedControllerUsesAmsLockAndAllUsersStillRequiresSameProcess() {
        val service = NewService()
        val endpoint = Endpoint()
        val record = NewRegistered(service, endpoint).apply { add(NewFilter(this)) }
        service.mBroadcastController.mRegisteredReceivers[endpoint] = record
        val server = HukoriRegisteredReceivers(service, ::newType)
        for (user in listOf(0, 10, 999)) server.ready(endpoint, 10001, 1234, user)
        assertThrows(IllegalStateException::class.java) { server.ready(endpoint, 10001, 1235, 10) }
        service.mBroadcastController.mRegisteredReceivers.remove(endpoint)
        assertThrows(IllegalStateException::class.java) { server.ready(endpoint, 10001, 1234, 0) }
        service.mBroadcastController = Controller(NewService())
        assertThrows(IllegalStateException::class.java) { HukoriRegisteredReceivers(service, ::newType) }
    }
}
