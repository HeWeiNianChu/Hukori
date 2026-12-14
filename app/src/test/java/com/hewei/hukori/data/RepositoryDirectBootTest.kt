package com.hewei.hukori.data

import android.app.Application
import android.content.*
import android.content.pm.ProviderInfo
import android.os.*
import android.os.Process
import com.google.protobuf.ByteString
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Production Repository/Provider path; CE denial and Binder failures are owned test substitutions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE,application=Application::class)
class RepositoryDirectBootTest {
    private class GuardedContext(
        cachedSettings: Map<String,String>? = null,
        private val cacheRead: () -> Unit = {},
    ) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        init {
            cachedSettings?.let {
                val prefs=super.createDeviceProtectedStorageContext().getSharedPreferences("hukori-client-cache",0)
                check(prefs.edit().putString("settings",Wire.json.encodeToString(it)).commit())
            }
        }
        override fun createDeviceProtectedStorageContext():Context {
            val protectedContext=super.createDeviceProtectedStorageContext()
            return object:ContextWrapper(protectedContext) {
                override fun getSharedPreferences(name:String,mode:Int):SharedPreferences {
                    val prefs=protectedContext.getSharedPreferences(name,mode)
                    if(name!="hukori-client-cache")return prefs
                    return object:SharedPreferences by prefs {
                        override fun getString(key:String?,defValue:String?):String? {
                            val value=prefs.getString(key,defValue)
                            if(key=="settings")cacheRead()
                            return value
                        }
                    }
                }
            }
        }
        val root=Files.createTempDirectory("hukori-direct-boot-").toFile()
        val user=shadowOf(getSystemService(UserManager::class.java))
        val credentialReads=AtomicInteger()
        val tokenReads=AtomicInteger()
        @Volatile var failTokens=false
        @Volatile var acceptShell=false
        val binds=AtomicInteger()
        @Volatile var shellConnection:ServiceConnection?=null
        override fun getApplicationContext():Context=this
        private fun checkCe(){credentialReads.incrementAndGet();check(getSystemService(UserManager::class.java).isUserUnlocked){"CE touched while locked"}}
        override fun getFilesDir():File {checkCe();return File(root,"files").apply{mkdirs()}}
        override fun getCacheDir():File {checkCe();return File(root,"cache").apply{mkdirs()}}
        override fun getSharedPreferences(name:String,mode:Int):android.content.SharedPreferences {
            checkCe()
            if(name=="hukori-external-tokens"){tokenReads.incrementAndGet();check(!failTokens){"owned token read failure"}}
            return super.getSharedPreferences(name,mode)
        }
        override fun bindService(intent:Intent,connection:ServiceConnection,flags:Int):Boolean {binds.incrementAndGet();shellConnection=connection;return acceptShell}
        override fun unbindService(connection:ServiceConnection) {shellConnection=null}
    }
    private class Runtime(val version:Int=5) {
        var death:IBinder.DeathRecipient?=null
        @Volatile var rejectLink=false
        @Volatile var failLifecycle=false
        @Volatile var failShell=false
        @Volatile var failNotification=false
        @Volatile var failOccurrences=false
        @Volatile var failScreenshot=false
        val screenshotCalls=AtomicInteger()
        val screenshotHosts=ConcurrentHashMap.newKeySet<Any>()
        var beforeOccurrences:(()->Unit)?=null
        val shellCalls=AtomicInteger()
        val notificationCalls=AtomicInteger()
        var beforeLifecycle:(()->Unit)?=null
        var beforeLink:(()->Unit)?=null
        val lifecycleCalls=AtomicInteger()
        @Volatile var listener:IHukoriRuntimeLifecycle?=null
        val binder=object:Binder(){
            override fun linkToDeath(recipient:IBinder.DeathRecipient,flags:Int){beforeLink?.invoke();if(rejectLink)throw DeadObjectException();death=recipient}
            override fun unlinkToDeath(recipient:IBinder.DeathRecipient,flags:Int):Boolean {if(death!==recipient)return false;death=null;return true}
        }
        val endpoint=Proxy.newProxyInstance(IHukoriRuntime::class.java.classLoader,arrayOf(IHukoriRuntime::class.java)){proxy,method,args->
            when(method.name){
                "asBinder"->binder
                "getProtocolVersion"->version // Default excludes unrelated platform windows.
                "registerLifecycleListener"->{lifecycleCalls.incrementAndGet();listener=args!![0] as IHukoriRuntimeLifecycle;beforeLifecycle?.invoke();check(!failLifecycle){"owned lifecycle failure"};null}
                "unregisterLifecycleListener"->{null}
                "attachShell"->{shellCalls.incrementAndGet();check(!failShell);null}
                "attachScreenshotHost"->{screenshotCalls.incrementAndGet();screenshotHosts+=requireNotNull(args?.get(0));check(!failScreenshot);null}
                "notificationAppReady"->{notificationCalls.incrementAndGet();check(!failNotification);null}
                "getActiveExternalOccurrences"->{check(!failOccurrences);beforeOccurrences?.invoke();Wire.json.encodeToString(ExternalOccurrenceSnapshot("new-epoch",emptyList()))}
                "equals"->proxy===args?.get(0)
                "hashCode"->System.identityHashCode(proxy)
                "toString"->"owned-runtime"
                else->when(method.returnType){Boolean::class.javaPrimitiveType->false;Int::class.javaPrimitiveType->0;Long::class.javaPrimitiveType->0L;else->null}
            }
        } as IHukoriRuntime
        init {binder.attachInterface(endpoint,"com.hewei.hukori.ipc.IHukoriRuntime")}
    }
    private class Store : IHukoriStore.Stub() {
        val entries=ConcurrentHashMap<Pair<String,String>,P.Entry>()
        val commits=AtomicInteger();val listenerCalls=AtomicInteger()
        val metadataReads=AtomicInteger()
        val unlinked=CountDownLatch(1)
        @Volatile var rejectLink=false
        var beforeListener:(()->Unit)?=null
        var afterSettingsRead:(()->Unit)?=null
        @Volatile var listener:IHukoriStoreListener?=null
        fun setting(key:String,value:String) {
            entries["settings" to key]=P.Entry.newBuilder().setDomain("settings").setKey(key)
                .setValue(ByteString.copyFromUtf8(value)).build()
        }
        fun migrated()=apply {
            entries["migration" to "app-v1"]=P.Entry.newBuilder().setDomain("migration").setKey("app-v1")
                .setValue(ByteString.copyFromUtf8("system-preferred")).build()
        }
        @Volatile var failCommit=false
        @Volatile var failListener=false
        var death:IBinder.DeathRecipient?=null
        override fun linkToDeath(recipient:IBinder.DeathRecipient,flags:Int){if(rejectLink)throw DeadObjectException();death=recipient}
        override fun unlinkToDeath(recipient:IBinder.DeathRecipient,flags:Int):Boolean {if(death!==recipient)return false;death=null;unlinked.countDown();return true}
        override fun request(request:ByteArray):ByteArray {
            val q=P.Request.parseFrom(request)
            val response=P.Response.newBuilder().setVersion(1).setLibraryVersion(3).setEngine("sqlite-relational").setGeneration(commits.get().toLong())
            when(q.operation){
                "entry"->entries[q.domain to q.key]?.let {response.addEntries(it).setTotalBytes(it.value.size().toLong())}
                "entries"->{
                    response.addAllEntries(entries.values.filter{it.domain==q.domain&&it.key>q.key}.sortedBy{it.key})
                    if(q.domain=="settings"&&q.key.isEmpty()) {
                        metadataReads.incrementAndGet();afterSettingsRead?.invoke()
                    }
                }
                "query"->response.page=P.Page.newBuilder().setGeneration(commits.get().toLong()).build()
                "commit"->{check(!failCommit){"owned commit failure"};q.mutation.putsList.forEach{entries[it.domain to it.key]=it};response.commit=P.Commit.newBuilder().setId(q.mutation.requestId).setGeneration(commits.incrementAndGet().toLong()).setDurable(true).build()}
                "hello","status"->Unit
                else->error("Unexpected owned operation ${q.operation}")
            }
            return response.build().toByteArray()
        }
        override fun registerClipboardListener(listener: com.hewei.hukori.ipc.IHukoriClipboardListener) {}
        override fun unregisterClipboardListener(listener: com.hewei.hukori.ipc.IHukoriClipboardListener) {}
        override fun openClipboard(id: String, kind: String): android.os.ParcelFileDescriptor = error("not supported in this fixture")
        override fun getTransportVersion()=3
        override fun registerListener(listener:IHukoriStoreListener){
            listenerCalls.incrementAndGet();beforeListener?.invoke()
            check(!failListener){"owned listener failure"};this.listener=listener
        }
        override fun unregisterListener(listener:IHukoriStoreListener){if(this.listener===listener)this.listener=null}
        override fun openRule(request:ByteArray):ParcelFileDescriptor=error("Not used")
        override fun openGesture(id:String):ParcelFileDescriptor=error("Not used")
        override fun commitGesture(mutation:ParcelFileDescriptor):ByteArray=error("Not used")
    }
    private class Fixture(locked:Boolean=true,cachedSettings:Map<String,String>?=null,
        cacheRead:()->Unit={},drainCache:Boolean=true):AutoCloseable {
        val context=GuardedContext(cachedSettings,cacheRead).also{it.user.setUserUnlocked(!locked)}
        val repo=Repository(context)
        val io=ReflectionHelpers.getField<ScheduledThreadPoolExecutor>(repo,"io")
        init{if(drainCache)io.submit{}.get(5,TimeUnit.SECONDS)}
        fun waitFor(vararg wanted:Pair<String,StartupState>)=runBlocking {
            try {withTimeout(5000){repo.startupStatus.first{value->wanted.all{(key,state)->value[key]?.state==state}}}}
            catch(error:TimeoutCancellationException){throw AssertionError("Wanted ${wanted.toList()}, got ${repo.startupStatus.value}; logs=${org.robolectric.shadows.ShadowLog.getLogsForTag("HukoriStartup")}",error)}
        }
        fun unlock(){context.user.setUserUnlocked(true);context.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED));shadowOf(Looper.getMainLooper()).idle()}
        override fun close(){
            context.user.setUserUnlocked(true)
            repo.closeStartup();repo.closeApplicationDirectory()
            io.shutdown();check(io.awaitTermination(5,TimeUnit.SECONDS))
            val external=ReflectionHelpers.getField<Lazy<ExternalIngress>>(repo,"external\$delegate")
            if(external.isInitialized())ReflectionHelpers.getField<CoroutineScope>(external.value,"scope").cancel()
            check(context.root.deleteRecursively())
        }
    }
    private fun provider(f:Fixture):BridgeProvider {
        val app=HukoriApplication()
        ReflectionHelpers.setField(app,"repository\$delegate",lazyOf(f.repo))
        return BridgeProvider().apply {
            attachInfo(object:ContextWrapper(f.context){override fun getApplicationContext():Context=app},
                ProviderInfo().apply{authority=Wire.AUTHORITY;exported=true})
        }
    }
    private fun register(provider:BridgeProvider,runtime:Runtime,store:Store) {
        ShadowBinder.setCallingUid(Process.SYSTEM_UID)
        try {provider.call(Protocol.REGISTER,null,Bundle().apply {
            putBinder(Protocol.BINDER,runtime.binder);putBinder(Protocol.STORE_BINDER,store)
        })} finally {ShadowBinder.reset()}
    }
    @Test fun interleavedProviderRequestsCannotMixRuntimeAndStoreGenerations()=Fixture().use { f ->
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val old=Runtime().also { it.beforeLink={entered.countDown();check(release.await(5,TimeUnit.SECONDS))} }
        val next=Runtime();val oldStore=Store();val nextStore=Store()
        val provider=provider(f)
        val worker=Executors.newSingleThreadExecutor()
        try {
            val pending=worker.submit<Result<Unit>> {runCatching {register(provider,old,oldStore)}}
            check(entered.await(5,TimeUnit.SECONDS))
            register(provider,next,nextStore)
            release.countDown();pending.get(5,TimeUnit.SECONDS)
            assertSame(next.endpoint,f.repo.runtime.value)
            assertSame(nextStore,f.repo.client?.remote)
        } finally {release.countDown();worker.shutdown();check(worker.awaitTermination(5,TimeUnit.SECONDS))}
    }
    @Test fun sameBinderRequestSupersedesEarlierUnpublishedReplacement()=Fixture().use { f ->
        val active=Runtime();f.repo.connect(active.binder)
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val old=Runtime().also {it.beforeLink={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}}
        val worker=Executors.newSingleThreadExecutor()
        try {
            val pending=worker.submit<Result<Unit>> {runCatching {f.repo.connect(old.binder)}}
            check(entered.await(5,TimeUnit.SECONDS))
            f.repo.connect(active.binder)
            release.countDown();pending.get(5,TimeUnit.SECONDS)
            assertSame(active.endpoint,f.repo.runtime.value)
        } finally {release.countDown();worker.shutdown();check(worker.awaitTermination(5,TimeUnit.SECONDS))}
    }
    @Test fun lateCacheReadCannotOverwritePublishedSystemSettings() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val cached=mapOf("layout:direct" to Wire.json.encodeToString(ListPreferences(columns=1)))
        Fixture(cachedSettings=cached,cacheRead={entered.countDown();check(release.await(5,TimeUnit.SECONDS))},drainCache=false).use { f ->
            try {
                check(entered.await(5,TimeUnit.SECONDS))
                val store=Store().migrated().apply {setting("layout:direct",Wire.json.encodeToString(ListPreferences(columns=3)))}
                f.repo.connectStore(store)
                f.waitFor("store.metadata" to StartupState.COMPLETE)
                assertEquals(3,f.repo.directLayout.value.columns)
                release.countDown();f.io.submit{}.get(5,TimeUnit.SECONDS)
                assertEquals(3,f.repo.directLayout.value.columns)
            } finally {release.countDown()}
        }
    }
    @Test fun successfulListenerRegistrationRefreshesChangesMissedByInitialRead()=Fixture().use { f ->
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val store=Store().migrated().apply {
            setting("layout:direct",Wire.json.encodeToString(ListPreferences(columns=1)))
            beforeListener={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
        }
        try {
            f.repo.connectStore(store);check(entered.await(5,TimeUnit.SECONDS))
            f.waitFor("store.metadata" to StartupState.COMPLETE)
            store.setting("layout:direct",Wire.json.encodeToString(ListPreferences(columns=3)))
            release.countDown()
            runBlocking {withTimeout(5000){f.repo.directLayout.first{it.columns==3}}}
            f.waitFor("store.listener" to StartupState.COMPLETE,"store.metadata" to StartupState.COMPLETE)
            assertEquals(1,store.listenerCalls.get())
        } finally {release.countDown()}
    }
    @Test fun notificationsDuringMetadataReadCoalesceAndRefreshAfterTheRead()=Fixture().use { f ->
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val store=Store().migrated()
        f.repo.connectStore(store)
        f.waitFor("store.listener" to StartupState.COMPLETE,"store.metadata" to StartupState.COMPLETE)
        val listener=requireNotNull(store.listener)
        val before=store.metadataReads.get()
        store.afterSettingsRead={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
        try {
            listener.onStoreChanged(Process.myUid()/100000,1)
            check(entered.await(5,TimeUnit.SECONDS))
            store.setting("layout:direct",Wire.json.encodeToString(ListPreferences(columns=3)))
            repeat(200){listener.onStoreChanged(Process.myUid()/100000,2)}
            store.afterSettingsRead=null;release.countDown()
            runBlocking {withTimeout(5000){f.repo.directLayout.first{it.columns==3}}}
            f.waitFor("store.metadata" to StartupState.COMPLETE)
            assertEquals(2,store.metadataReads.get()-before)
            assertEquals(1,store.listenerCalls.get())
        } finally {store.afterSettingsRead=null;release.countDown()}
    }
    @Test fun blockedOldMetadataDoesNotBlockOrOverwriteReplacement()=Fixture().use { f ->
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val old=Store().migrated().apply {
            setting("layout:direct",Wire.json.encodeToString(ListPreferences(columns=1)))
        }
        f.repo.connectStore(old)
        f.waitFor("store.metadata" to StartupState.COMPLETE,"store.listener" to StartupState.COMPLETE)
        val lateListener=requireNotNull(old.listener)
        old.afterSettingsRead={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
        try {
            lateListener.onStoreChanged(Process.myUid()/100000,1)
            check(entered.await(5,TimeUnit.SECONDS))
            val next=Store().migrated().apply {setting("layout:direct",Wire.json.encodeToString(ListPreferences(columns=3)))}
            f.repo.connectStore(next)
            runBlocking {withTimeout(5000){f.repo.directLayout.first{it.columns==3}}}
            f.waitFor("store.metadata" to StartupState.COMPLETE,"store.listener" to StartupState.COMPLETE)
            release.countDown();check(old.unlinked.await(5,TimeUnit.SECONDS))
            lateListener.onStoreChanged(Process.myUid()/100000,2)
            assertEquals(3,f.repo.directLayout.value.columns)
            assertSame(next,f.repo.client?.remote)
        } finally {old.afterSettingsRead=null;release.countDown()}
    }
    @Test fun storeLinkFailureStillAcceptsRuntimeAndPreservesThePreviousStore()=Fixture().use { f ->
        val old=Store();f.repo.connectStore(old)
        val runtime=Runtime();val next=Store().also {it.rejectLink=true}
        assertThrows(DeadObjectException::class.java){f.repo.registerRuntime(runtime.binder,next)}
        assertSame(runtime.endpoint,f.repo.runtime.value)
        assertSame(old,f.repo.client?.remote)
        next.rejectLink=false;f.repo.registerRuntime(runtime.binder,next)
        assertSame(next,f.repo.client?.remote)
    }
    @Test fun newerRuntimeOnlyRegistrationInvalidatesAnOlderUnpublishedStore()=Fixture().use { f ->
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val old=Runtime().also {it.beforeLink={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}}
        val oldStore=Store();val next=Runtime()
        val worker=Executors.newSingleThreadExecutor()
        try {
            val pending=worker.submit<Result<Unit>> {runCatching {f.repo.registerRuntime(old.binder,oldStore)}}
            check(entered.await(5,TimeUnit.SECONDS))
            f.repo.registerRuntime(next.binder,null)
            release.countDown();pending.get(5,TimeUnit.SECONDS)
            assertSame(next.endpoint,f.repo.runtime.value)
            assertNull(f.repo.client)
        } finally {release.countDown();worker.shutdown();check(worker.awaitTermination(5,TimeUnit.SECONDS))}
    }
    @Test @Config(sdk=[26,35]) fun providerAcceptsBothBindersWithoutCredentialAccessAndUnlockContinues()=Fixture().use{f->
        val runtime=Runtime();val store=Store()
        val app=HukoriApplication()
        ReflectionHelpers.setField(app,"repository\$delegate",lazyOf(f.repo))
        val provider=BridgeProvider()
        provider.attachInfo(object:ContextWrapper(f.context){override fun getApplicationContext():Context=app},ProviderInfo().apply{authority=Wire.AUTHORITY;exported=true})
        ShadowBinder.setCallingUid(Process.SYSTEM_UID)
        try{provider.call(Protocol.REGISTER,null,Bundle().apply{putBinder(Protocol.BINDER,runtime.binder);putBinder(Protocol.STORE_BINDER,store)})}finally{ShadowBinder.reset()}
        assertSame(runtime.endpoint,f.repo.runtime.value);assertSame(store,f.repo.client?.remote)
        f.waitFor("runtime.lifecycle" to StartupState.COMPLETE,"store.hello" to StartupState.COMPLETE,"store.migration" to StartupState.WAITING_UNLOCK)
        assertEquals(0,f.context.credentialReads.get());assertEquals(0,store.commits.get())
        assertNull(store.entries["migration" to "app-v1"])
        assertEquals(StoreConnectionState.READ_ONLY_CACHE,f.repo.connection.value)
        f.unlock();f.waitFor("runtime.external" to StartupState.COMPLETE,"runtime.attachments" to StartupState.COMPLETE,"store.metadata" to StartupState.COMPLETE)
        assertEquals(1,store.commits.get());assertEquals(StoreConnectionState.CONNECTED,f.repo.connection.value)
        assertNotNull(store.entries["migration" to "app-v1"])
        f.repo.registerRuntime(runtime.binder,store)
        assertEquals(1,runtime.lifecycleCalls.get());assertEquals(1,f.context.tokenReads.get())
    }
    @Test fun sameBinderRecoversFailedTokensWithoutReplacingKeysOrOtherMessages()=Fixture(false).use{f->
        val preferences=RuntimeEnvironment.getApplication().getSharedPreferences("hukori-external-tokens",0)
        assertTrue(preferences.edit().putString("call:owned","existing-call-token").putString("menu:owned","existing-menu-token").commit())
        f.context.failTokens=true
        val runtime=Runtime();f.repo.connect(runtime.binder)
        f.waitFor("runtime.external" to StartupState.FAILED,"runtime.lifecycle" to StartupState.COMPLETE)
        f.repo.message.value="owned unrelated error"
        f.context.failTokens=false;f.repo.connect(runtime.binder)
        f.waitFor("runtime.attachments" to StartupState.COMPLETE)
        assertEquals("existing-call-token",f.repo.external.token("call:owned"))
        assertEquals("existing-menu-token",f.repo.external.menuToken("owned"))
        assertTrue(f.repo.external.verify("call:owned","existing-call-token"));assertFalse(f.repo.external.verify("call:owned","wrong"))
        assertEquals("owned unrelated error",f.repo.message.value)
        assertEquals(1,runtime.lifecycleCalls.get())
    }
    @Test fun partialMigrationFailureCannotWriteMarkerAndSameBinderRecovers()=Fixture(false).use{f->
        val store=Store().also{it.failCommit=true;it.failListener=true}
        f.repo.connectStore(store)
        f.waitFor("store.migration" to StartupState.FAILED,"store.listener" to StartupState.FAILED)
        assertNull(store.entries["migration" to "app-v1"]);assertEquals(StoreConnectionState.READ_ONLY_CACHE,f.repo.connection.value)
        store.failCommit=false;store.failListener=false;f.repo.connectStore(store)
        f.waitFor("store.metadata" to StartupState.COMPLETE,"store.listener" to StartupState.COMPLETE)
        assertEquals(1,store.commits.get());assertEquals(2,store.listenerCalls.get())
    }
    @Test fun failedDeathLinkNeverPublishesRuntimeButStoreIsStillAccepted()=Fixture().use{f->
        val runtime=Runtime().also{it.rejectLink=true};val store=Store()
        assertThrows(DeadObjectException::class.java){f.repo.registerRuntime(runtime.binder,store)}
        assertNull(f.repo.runtime.value);assertSame(store,f.repo.client?.remote)
        runtime.rejectLink=false;f.repo.registerRuntime(runtime.binder,store)
        assertSame(runtime.endpoint,f.repo.runtime.value)
    }
    @Test fun staleCompletionAndDeathCannotRetireReplacement()=Fixture().use{f->
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val old=Runtime().also{it.beforeLifecycle={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}}
        f.repo.connect(old.binder);check(entered.await(5,TimeUnit.SECONDS))
        val lateDeath=requireNotNull(old.death);val oldListener=requireNotNull(old.listener)
        val next=Runtime();f.repo.connect(next.binder)
        try {
            f.waitFor("runtime.lifecycle" to StartupState.COMPLETE)
            assertTrue(oldListener.onRuntimeRetiring(1));lateDeath.binderDied()
            assertSame(next.endpoint,f.repo.runtime.value)
        } finally {release.countDown()}
    }
    @Test fun lifecycleAndNotificationFailuresRecoverIndependently()=Fixture(false).use{f->
        val runtime=Runtime(31).also{it.failLifecycle=true;it.failNotification=true}
        f.repo.connect(runtime.binder)
        f.waitFor("runtime.lifecycle" to StartupState.FAILED,"runtime.notification" to StartupState.FAILED,"runtime.external" to StartupState.COMPLETE)
        runtime.failLifecycle=false;runtime.failNotification=false;f.repo.registerRuntime(runtime.binder,null)
        f.waitFor("runtime.lifecycle" to StartupState.COMPLETE,"runtime.notification" to StartupState.COMPLETE)
        assertEquals(2,runtime.lifecycleCalls.get());assertEquals(2,runtime.notificationCalls.get())
        assertEquals(1,f.context.tokenReads.get())
    }
    @Test fun shellWaitsForCallbackAndFailedAttachRetriesWithoutDuplicateBinding()=Fixture().use{f->
        f.context.acceptShell=true
        val runtime=Runtime().also{it.failShell=true};f.repo.connect(runtime.binder)
        f.waitFor("runtime.shell" to StartupState.WAITING_EVENT)
        val connection=requireNotNull(f.context.shellConnection);val name=ComponentName("owned","shell")
        connection.onServiceConnected(name,Binder())
        f.waitFor("runtime.shell" to StartupState.FAILED)
        runtime.failShell=false;f.repo.connect(runtime.binder)
        f.waitFor("runtime.shell" to StartupState.COMPLETE)
        assertEquals(1,f.context.binds.get());assertEquals(2,runtime.shellCalls.get())
        connection.onServiceDisconnected(name);f.waitFor("runtime.shell" to StartupState.WAITING_EVENT)
        connection.onServiceConnected(name,Binder());f.waitFor("runtime.shell" to StartupState.COMPLETE)
        assertEquals(1,f.context.binds.get());assertEquals(3,runtime.shellCalls.get());assertEquals(0,f.context.credentialReads.get())
    }
    @Test @Config(sdk=[26]) fun failedScreenshotAttachReusesOwnedHostAndDoesNotBlockOtherStages()=Fixture(false).use{f->
        val runtime=Runtime(46).also{it.failScreenshot=true};f.repo.connect(runtime.binder)
        f.waitFor("runtime.screenshot" to StartupState.FAILED,"runtime.attachments" to StartupState.COMPLETE,"runtime.notification" to StartupState.COMPLETE)
        runtime.failScreenshot=false;f.repo.connect(runtime.binder)
        f.waitFor("runtime.screenshot" to StartupState.COMPLETE)
        assertEquals(2,runtime.screenshotCalls.get());assertEquals(1,runtime.screenshotHosts.size)
        assertEquals(1,runtime.lifecycleCalls.get());assertEquals(1,runtime.notificationCalls.get())
    }
    @Test fun uncertainAttachmentsSurviveReadFailureAndStaleSnapshot()=Fixture(false).use{f->
        val external=f.repo.external
        val capture=ReflectionHelpers.getField<com.hewei.hukori.runtime.ExternalAttachmentCapture>(external,"attachments")
        val runtime=Runtime(46);var current=true
        runBlocking {
            val id=java.util.UUID.randomUUID().toString()
            capture.begin(id);val file=capture.file(id,0);file.writeText("owned data")
            capture.copied(id);capture.submitting(id,"old-epoch");capture.finish(id,true)
            runtime.failOccurrences=true
            assertTrue(runCatching{external.initialize(runtime.endpoint){current}}.isFailure);assertTrue(file.exists())
            runtime.failOccurrences=false;runtime.beforeOccurrences={current=false}
            external.initialize(runtime.endpoint){current};assertTrue(file.exists())
        }
    }
    @Test fun lockedRetirementDoesNotCreateExecutionMonitorOrExternalStorage()=Fixture().use{f->
        val runtime=Runtime();val store=Store();f.repo.registerRuntime(runtime.binder,store)
        assertTrue(f.repo.retireRuntime(runtime.binder))
        assertEquals(0,f.context.credentialReads.get());assertNull(f.repo.runtime.value);assertNull(f.repo.client)
    }
}
