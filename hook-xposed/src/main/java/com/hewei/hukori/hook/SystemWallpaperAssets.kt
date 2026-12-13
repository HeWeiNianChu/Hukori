package com.hewei.hukori.hook

import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.hewei.hukori.model.WallpaperAction
import com.hewei.hukori.runtime.HukoriUserContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** One original FD per user/hash while prepared plans or executions use it. Opening and final
 * close happen outside the pool monitor; a cancelled opener still owns its eventual cleanup. */
internal class SystemWallpaperAssets(context: Context, private val user: () -> Int) : AutoCloseable {
    private val contexts=HukoriUserContext(context)
    private class Entry(val key: Pair<Int,String>) { val ready=CompletableFuture<ParcelFileDescriptor>();var refs=0 }
    private val gate=Any()
    private val entries=HashMap<Pair<Int,String>,Entry>()
    private val live=HashSet<Entry>()
    private var closed=false
    private class Lease(val descriptor: ParcelFileDescriptor, private val release: () -> Unit) : AutoCloseable {
        private val closed=AtomicBoolean()
        override fun close() { if(closed.compareAndSet(false,true))release() }
    }
    private fun acquire(id: String, selected: Int): Lease {
        WallpaperAction.assetId(WallpaperAction.ASSET_PREFIX+id)
        var initialize=false
        val entry=synchronized(gate) {
            check(!closed && selected==user()) { "原图资源作用域已结束" }
            entries.getOrPut(selected to id) {
                require(live.size<512) { "在用原图超过 512 项" }
                initialize=true;Entry(selected to id).also(live::add)
            }.also { it.refs++ }
        }
        if(initialize) try {
            val identity=Binder.clearCallingIdentity()
            val fd=try { requireNotNull(contexts.forUser(selected).contentResolver.openFileDescriptor(
                Uri.parse("content://com.hewei.hukori.image-assets/$id"),"r")) { "壁纸原图不可用" } }
                finally { Binder.restoreCallingIdentity(identity) }
            entry.ready.complete(fd)
        } catch(t:Throwable) { entry.ready.completeExceptionally(t) }
        try { return Lease(entry.ready.get()) { release(entry) } }
        catch(t:Throwable) { release(entry);throw t }
    }
    private fun release(entry: Entry) {
        val last=synchronized(gate) { check(entry.refs>0);if(--entry.refs==0){entries.remove(entry.key,entry);true}else false }
        if(last) entry.ready.whenComplete { fd, _ ->
            try { fd?.close();synchronized(gate) { live.remove(entry) } }
            catch(_:Exception) { /* Keep the failed close in retirement accounting. */ }
        }
    }
    fun retain(ids: Set<String>): AutoCloseable {
        val selected=user();val leases=ArrayList<AutoCloseable>()
        try { ids.forEach { leases+=acquire(it,selected) } }
        catch(t:Throwable) { leases.asReversed().forEach { runCatching { it.close() }.exceptionOrNull()?.let(t::addSuppressed) };throw t }
        val ended=AtomicBoolean()
        return AutoCloseable { if(ended.compareAndSet(false,true))leases.asReversed().forEach { it.close() } }
    }
    fun duplicate(id: String, selected: Int): ParcelFileDescriptor = acquire(id,selected).use { ParcelFileDescriptor.dup(it.descriptor.fileDescriptor) }
    /** Durable notification callbacks can outlive their producing rule version and process. */
    fun notificationOwner(selected: Int, owner: String, ids: Set<String>) {
        val identity=Binder.clearCallingIdentity()
        try { contexts.forUser(selected).contentResolver.call(Uri.parse("content://com.hewei.hukori.image-assets"),"owner",owner,
            Bundle().apply { putStringArrayList("images",ArrayList(ids)) }) ?: error("原图引用保存失败") }
        finally { Binder.restoreCallingIdentity(identity) }
    }
    fun isReleased()=synchronized(gate) { live.isEmpty() }
    override fun close() { synchronized(gate) { closed=true } }
}
