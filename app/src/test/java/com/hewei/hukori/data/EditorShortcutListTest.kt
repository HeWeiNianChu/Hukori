package com.hewei.hukori.data

import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class EditorShortcutListTest {
    private fun service(query:(String)->ShortcutList)=Proxy.newProxyInstance(IHukoriRuntime::class.java.classLoader,arrayOf(IHukoriRuntime::class.java)) { self,method,args ->
        when(method.name) {
            "getProtocolVersion"->ShortcutCapabilities.MIN_RUNTIME_VERSION
            "queryShortcuts"->Wire.json.encodeToString(query(args!![0] as String))
            "equals"->self===args?.get(0)
            "hashCode"->System.identityHashCode(self)
            "toString"->"owned shortcut query"
            else->error("Unexpected Binder method: ${method.name}")
        }
    } as IHukoriRuntime
    private fun listing(pkg:String,id:String)=ShortcutList(listOf(ShortcutChoice(ShortcutTarget(packageName=pkg,userId=0,id=id))))
    private fun withOwner(runtime:MutableStateFlow<IHukoriRuntime?>,block:(EditorShortcutList)->Unit) {
        val executor=Executors.newSingleThreadExecutor{Thread(it,"hukori-shortcut-list-test")}
        val dispatcher=executor.asCoroutineDispatcher();val owner=EditorShortcutList(runtime,dispatcher)
        try{block(owner)}finally{owner.close();runBlocking{withTimeout(5000){owner.awaitClosed()}};dispatcher.close();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS))}
    }
    @Test fun oneInFlightReadAndOnlyLatestPendingSelectionAreRetained() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val calls=LinkedBlockingQueue<String>()
        val runtime=MutableStateFlow<IHukoriRuntime?>(service { pkg ->
            calls.add(pkg);if(pkg=="owned.first"){entered.countDown();check(release.await(5,TimeUnit.SECONDS))};listing(pkg,pkg)
        })
        withOwner(runtime){owner->
            try {
                owner.load(ShortcutTarget(packageName="owned.first"),false);assertTrue(entered.await(5,TimeUnit.SECONDS))
                owner.load(ShortcutTarget(packageName="owned.middle"),false)
                owner.load(ShortcutTarget(packageName="owned.last"),false)
                assertEquals(listOf("owned.first"),calls.toList())
                release.countDown()
                val result=runBlocking{withTimeout(5000){owner.state.first{!it.loading && it.listing.items.firstOrNull()?.target?.id=="owned.last"}}}
                assertEquals("owned.last",result.listing.items.single().target.packageName)
                owner.load(ShortcutTarget(packageName="owned.last"),false)
                assertEquals(listOf("owned.first","owned.last"),calls.toList())
            } finally {release.countDown()}
        }
    }
    @Test fun replacementInvalidatesTheSamePackageAndOldResponseCannotWin() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val count=AtomicInteger()
        val runtime=MutableStateFlow<IHukoriRuntime?>(service { pkg ->entered.countDown();check(release.await(5,TimeUnit.SECONDS));listing(pkg,"old")})
        withOwner(runtime){owner->
            try {
                owner.load(ShortcutTarget(packageName="owned.app"),false);assertTrue(entered.await(5,TimeUnit.SECONDS))
                runtime.value=service { pkg ->count.incrementAndGet();listing(pkg,"new") }
                release.countDown()
                runBlocking{withTimeout(5000){owner.state.first{!it.loading && it.listing.items.firstOrNull()?.target?.id=="new"}}}
                assertEquals(1,count.get())
                owner.close();assertTrue(owner.state.value.listing.items.isEmpty())
            } finally {release.countDown()}
        }
    }
    @Test fun lateReadAfterCloseCannotReviveTheCache() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val runtime=MutableStateFlow<IHukoriRuntime?>(service{pkg->entered.countDown();check(release.await(5,TimeUnit.SECONDS));listing(pkg,"late")})
        withOwner(runtime){owner->
            try {
                owner.load(ShortcutTarget(packageName="owned.app"),false);assertTrue(entered.await(5,TimeUnit.SECONDS))
                owner.close()
                assertNull(runBlocking{withTimeoutOrNull(30){owner.awaitClosed();true}})
                release.countDown();runBlocking{withTimeout(5000){owner.awaitClosed()}}
                assertEquals(EditorShortcutList.State(),owner.state.value)
            } finally {release.countDown()}
        }
    }
}
