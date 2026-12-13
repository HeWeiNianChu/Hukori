package com.hewei.hukori.hook

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.Menu
import android.view.MenuItem
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.ContextMenuPeerPlan
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.lang.reflect.Proxy
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Actual owner cleanup and module retry, with inert handles/menus; no DexKit or real Hooks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ContextMenuRetirementTest {
    private val unsafe=sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible=true }.get(null) as sun.misc.Unsafe
    private fun set(target:Any,name:String,value:Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible=true }.set(target,value)
    }
    private fun get(target:Any,name:String):Any = target.javaClass.getDeclaredField(name).apply { isAccessible=true }.get(target)
    private class BorrowedMenu {
        var fail=false
        var present=true
        val item=Proxy.newProxyInstance(MenuItem::class.java.classLoader,arrayOf(MenuItem::class.java)) { _,method,_ -> when(method.name) {
            "getItemId" -> 123
            "getIntent" -> Intent().setClassName("com.hewei.hukori",ContextMenuHooks.ENTRY).putExtra("menuId","owned")
            else -> null
        } } as MenuItem
        val menu=Proxy.newProxyInstance(Menu::class.java.classLoader,arrayOf(Menu::class.java)) { proxy,method,args -> when(method.name) {
            "size" -> if(present)1 else 0
            "getItem" -> item
            "removeItem" -> { check(!fail) { "owned cleanup failure" };present=false;null }
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy===args?.getOrNull(0)
            else -> null
        } } as Menu
    }
    private fun owner(menus:WeakHashMap<Menu,Boolean>,handles:List<AutoCloseable> = emptyList(),errors:MutableList<Throwable> = mutableListOf()):ContextMenuHooks {
        // Bypass only platform/DexKit discovery. Exercise the production close and retirement code.
        val owner=unsafe.allocateInstance(ContextMenuHooks::class.java) as ContextMenuHooks
        set(owner,"handles",CopyOnWriteArrayList(handles));set(owner,"gate",GenerationGate())
        set(owner,"drained",CompletableFuture<Unit>());set(owner,"retiredSignal",CompletableFuture<Unit>())
        set(owner,"menus",menus);set(owner,"main",Handler(Looper.getMainLooper()))
        set(owner,"plan",ContextMenuPeerPlan(0,1));set(owner,"cleanupQueued",AtomicBoolean())
        if(owner.javaClass.declaredFields.any { it.name=="retirementObserved" })set(owner,"retirementObserved",AtomicBoolean())
        set(owner,"failure",{ error:Throwable -> errors.add(error);Unit })
        // Unsafe skips the constructor default; retain its inert source-failure callback.
        set(owner,"sourceFailure",{ _:ContextMenuPeerPlan, _:Throwable -> Unit })
        return owner
    }
    @Test fun cleanupFailurePreservesOnlyFailedMenuAndContinuesOtherMenus() {
        val first=BorrowedMenu();val second=BorrowedMenu()
        val menus=WeakHashMap<Menu,Boolean>().apply { put(first.menu,true);put(second.menu,true) }
        val bad=if(menus.keys.first()===first.menu)first else second
        val good=if(bad===first)second else first
        bad.fail=true
        val errors=mutableListOf<Throwable>();val owner=owner(menus,errors=errors)
        var retired=0;owner.whenRetired { retired++ }
        try {
            owner.close();shadowOf(Looper.getMainLooper()).idle()
            assertFalse("A failing borrowed menu must not skip other menus",good.present)
            assertTrue(bad.present);assertEquals(setOf(bad.menu),menus.keys)
            assertFalse(owner.retired);assertEquals(0,retired);assertEquals(1,errors.size)
            bad.fail=false;owner.close();shadowOf(Looper.getMainLooper()).idle()
            assertFalse(bad.present);assertTrue(menus.isEmpty());assertTrue(owner.retired);assertEquals(1,retired)
        } finally { bad.fail=false;owner.close();shadowOf(Looper.getMainLooper()).idle() }
    }
    @Test fun failedUnhookKeepsOwnershipAndClosesOtherHandlesBeforeRetry() {
        var failedCalls=0;var otherCalls=0
        val failed=AutoCloseable { failedCalls++;check(failedCalls>1) { "owned unhook failure" } }
        val other=AutoCloseable { otherCalls++ }
        val owner=owner(WeakHashMap(),listOf(failed,other))
        try {
            assertThrows(IllegalStateException::class.java) { owner.close() }
            assertEquals(1,otherCalls);assertFalse(owner.retired)
            assertEquals(listOf(failed),get(owner,"handles"))
            owner.close();shadowOf(Looper.getMainLooper()).idle()
            assertTrue(owner.retired);assertEquals(2,failedCalls);assertEquals(1,otherCalls)
        } finally { owner.close();shadowOf(Looper.getMainLooper()).idle() }
    }
    @Test fun nextCatalogEventRetriesRetainedCleanupBeforePreparingAnotherOwner() {
        val menu=BorrowedMenu().apply { fail=true }
        val owner=owner(WeakHashMap<Menu,Boolean>().apply { put(menu.menu,true) })
        val module=HukoriModule()
        set(module,"backendProtocol",com.hewei.hukori.ipc.Protocol.RUNTIME_VERSION)
        @Suppress("UNCHECKED_CAST") val retiring=get(module,"retiringContextMenus") as MutableSet<ContextMenuHooks>
        retiring+=owner
        val retire=module.javaClass.getDeclaredMethod("retireContextMenus",ContextMenuHooks::class.java).apply { isAccessible=true }
        val prepare=module.javaClass.getDeclaredMethod("prepareContextMenus").apply { isAccessible=true }
        try {
            retire.invoke(module,owner);shadowOf(Looper.getMainLooper()).idle()
            assertFalse(owner.retired);assertTrue(owner in retiring)
            menu.fail=false
            // The catalog event must retry its previous cleanup even before a new peer is available.
            runCatching { prepare.invoke(module) }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("A later catalog event must be able to finish failed cleanup",owner.retired)
            assertTrue(retiring.isEmpty())
        } finally { menu.fail=false;retire.invoke(module,owner);shadowOf(Looper.getMainLooper()).idle() }
    }
}
