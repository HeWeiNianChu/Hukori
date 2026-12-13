package com.hewei.hukori.hook

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.*
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture

/** Event-only owner. Callback work is bounded and never reads storage or calls Binder. */
internal class ContextMenuHooks(context:Context,loader:ClassLoader,
    private val install:(Method,String,XposedInterface.Hooker)->AutoCloseable,
    private val failure:(Throwable)->Unit,
    private val sourceFailure:(ContextMenuPeerPlan,Throwable)->Unit={_,_->}):AutoCloseable {
    private val binding=ContextMenuBindings(context,loader)
    private val handles=java.util.concurrent.CopyOnWriteArrayList<AutoCloseable>()
    private val gate=GenerationGate()
    private val drained=CompletableFuture<Unit>()
    private val retiredSignal=CompletableFuture<Unit>()
    // Values contain no reference back to the borrowed menu/ActionMode or their Activity.
    private val menus=WeakHashMap<Menu,Boolean>()
    private val main=Handler(Looper.getMainLooper())
    @Volatile private var plan=ContextMenuPeerPlan(android.os.Process.myUid()/100000,0)
    @Volatile private var closing=false
    private val cleanupQueued=java.util.concurrent.atomic.AtomicBoolean()
    private val retirementObserved=java.util.concurrent.atomic.AtomicBoolean()
    val idle get()=gate.active==0L
    fun start(value:ContextMenuPeerPlan) {
        value.validate();plan=value
        binding.methods.forEach { (id,m) -> handles+=install(m,"context-menu:$id",XposedInterface.Hooker { chain ->
            if(!gate.enter())chain.proceed() else try { intercept(id,chain) } finally { gate.leave();if(closing && gate.active==0L)drained.complete(Unit) }
        }) }
    }
    fun update(value:ContextMenuPeerPlan) { value.validate();if(!closing && value.revision>=plan.revision)plan=value }
    private fun intercept(id:String,chain:XposedInterface.Chain):Any? {
        if(id.startsWith("popup:"))return present(chain)
        val value=plan
        val result=chain.proceed()
        try {
            val mode=chain.args[0] as ActionMode
            if(id=="destroy") { synchronized(menus) { menus.remove(mode.menu) };return result }
            if(id=="create" && result!=true)return result
            val menu=chain.args[1] as Menu
            if(menu.size()>256)return result
            val changed=removeOwn(menu)
            val view=binding.view(requireNotNull(chain.thisObject))
            if(view.selectionStart<0 || view.selectionEnd<0 || view.selectionEnd==view.selectionStart)return if(id=="prepare" && changed)true else result
            synchronized(menus) {
                if(menu !in menus && menus.size>=32)return result
                menus[menu]=true
            }
            val used=(0 until menu.size()).map { menu.getItem(it).itemId }.toMutableSet()
            value.entries.forEachIndexed { index,entry ->
                var itemId=0x0f000000+index
                while(itemId in used)itemId++
                used+=itemId
                menu.add(Menu.NONE,itemId,100+index,entry.title).setIntent(Intent(Intent.ACTION_PROCESS_TEXT)
                    .setType("text/plain").setClassName("com.hewei.hukori",ENTRY)
                    .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY,true).putExtra("menuId",entry.id).putExtra("token",entry.token))
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            }
            if(id=="prepare" && (changed || value.entries.isNotEmpty()))return true
        } catch(t:Exception) { failure(t);sourceFailure(value,t) }
        return result
    }
    private fun removeOwn(menu:Menu):Boolean {
        var changed=false
        (menu.size()-1 downTo 0).forEach { index ->
            val item=menu.getItem(index)
            if(own(item)) { menu.removeItem(item.itemId);changed=true }
        }
        return changed
    }
    private fun present(chain:XposedInterface.Chain):Any? {
        val value=plan
        val args=try { presentationArguments(chain,value) } catch(t:Exception) { failure(t);sourceFailure(value,t);null }
        // Never catch/retry the original platform call; it may already have had effects.
        return if(args==null)chain.proceed() else chain.proceed(args)
    }
    private fun presentationArguments(chain:XposedInterface.Chain,value:ContextMenuPeerPlan):Array<Any?>? {
        val items=chain.args[0] as? List<*> ?: return null
        if(items.size>320 || items.any { it !is MenuItem })return null
        @Suppress("UNCHECKED_CAST") val original=items as List<MenuItem>
        val known=synchronized(menus) { menus.keys.toList() }
        if(!known.any { menu -> menu.size()<=320 && (0 until menu.size()).any { index -> original.any { it===menu.getItem(index) } } })return null
        val order=value.order
        if(order.isEmpty())return null
        val listener=chain.args[1] as? MenuItem.OnMenuItemClickListener
        return chain.args.toTypedArray().also {
            it[0]=ContextMenuPresentation.items(original,order,::key)
            it[1]=MenuItem.OnMenuItemClickListener { item -> listener?.onMenuItemClick(ContextMenuPresentation.unwrap(item)) ?: false }
        }
    }
    private fun own(item:MenuItem)=item.intent?.component?.let { it.packageName=="com.hewei.hukori" && it.className==ENTRY }==true && item.intent?.hasExtra("menuId")==true
    private fun key(item:MenuItem)=if(own(item))ContextMenuSettings.customKey(item.intent?.getStringExtra("menuId").orEmpty()) else "android:${item.itemId}"
    override fun close() {
        closing=true;gate.pause();if(gate.active==0L)drained.complete(Unit)
        var error:Throwable?=null
        handles.toList().forEach { handle -> try { handle.close();handles.remove(handle) } catch(t:Throwable) { if(error==null)error=t else error!!.addSuppressed(t) } }
        if(handles.isEmpty() && cleanupQueued.compareAndSet(false,true))drained.thenRun {
            if(!main.post {
                try {
                    val borrowed=synchronized(menus) { menus.keys.toList() }
                    var problem:Throwable?=null
                    borrowed.forEach { menu ->
                        try {
                            check(menu.size()<=320) { "menu_cleanup_budget_exceeded" }
                            removeOwn(menu)
                            synchronized(menus) { menus.remove(menu) }
                        } catch(t:Throwable) { if(problem==null)problem=t else problem!!.addSuppressed(t) }
                    }
                    problem?.let { throw it }
                    plan=ContextMenuPeerPlan(plan.userId,plan.revision)
                    retiredSignal.complete(Unit)
                } catch(t:Throwable) { cleanupQueued.set(false);failure(t);sourceFailure(plan,t) }
            }) { cleanupQueued.set(false);val error=IllegalStateException("menu_cleanup_queue_closed");failure(error);sourceFailure(plan,error) }
        }
        error?.let { sourceFailure(plan,it);throw it }
    }
    // Retrying failed cleanup must not accumulate completion observers on the retained owner.
    fun whenRetired(callback:()->Unit) { if(retirementObserved.compareAndSet(false,true))retiredSignal.thenRun(callback) }
    val retired get()=retiredSignal.isDone
    companion object { const val ENTRY="com.hewei.hukori.ui.ExternalEntryActivity" }
}
