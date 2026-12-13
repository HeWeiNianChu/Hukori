package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import java.util.IdentityHashMap

/** Prepared accessors only; the old container tree is read once under the same WM lock. */
internal object ApplicationSourceSnapshots {
    /** setState is also called by ActivityRecord's constructor, before mState is initialized. */
    inline fun activity(record: Any, get: (Any, String) -> Any?, call: (Any, String) -> Any?,
        identity: (Any) -> Long): ApplicationObservations.Activity? {
        val state = get(record,"mState") as Enum<*>? ?: return null
        val info = get(record,"info") as? ActivityInfo ?: return null
        val owner = ApplicationObservations.Owner(info.packageName,info.applicationInfo.uid/100000)
        val task = call(record,"getTask")
        val component = ComponentName(info.packageName,info.name).flattenToShortString()
        // Do not serialize arbitrary Intent extras on the WM thread.
        val original = get(record,"intent") as? Intent
        val uri = original?.let { Intent().setComponent(it.component).setAction(it.action).setData(it.data).toUri(0).take(4096) }
        return ApplicationObservations.Activity(identity(record),owner,component,info.name,
            call(record,"getDisplayId") as Int,task?.let { get(it,"mTaskId") as Int } ?: -1,
            state.name,call(record,"isVisible") as Boolean,uri)
    }

    private val activityChildren = arrayOf("mActivityDisplays", "mStacks", "mTaskHistory", "mActivities")
    fun <T : Any> legacyActivities(root: Any, get: (Any, String) -> Any?, snapshot: (Any) -> T?): List<T> {
        val rows=ArrayList<T>()
        var visited=0
        fun visit(node:Any,depth:Int) {
            check(++visited<=32768){"Activity 容器基线超出预算"}
            if(depth==4) {
                snapshot(node)?.let { check(rows.size<8192){"Activity 基线超出条数预算"};rows.add(it) }
            } else {
                val key=activityChildren[depth]
                val children=get(node,key) as List<*>
                check(children.size<=8192){"Activity 容器基线超出预算"}
                children.forEach { visit(requireNotNull(it),depth+1) }
            }
        }
        visit(root,0)
        return rows
    }

    /** Hide resetPackageList inside cleanup without retaining a dying ProcessRecord afterwards. */
    class ProcessCleanup<T : Any> {
        class Ticket<T : Any> internal constructor(val record: Any, val before: T?) {
            internal var depth = 1
        }
        private val local=ThreadLocal<IdentityHashMap<Any,Ticket<T>>>()
        fun contains(record:Any)=local.get()?.containsKey(record)==true
        fun enter(record:Any, snapshot: () -> T?): Ticket<T> {
            val rows=local.get() ?: IdentityHashMap<Any,Ticket<T>>().also(local::set)
            rows[record]?.let { it.depth++; return it }
            try { return Ticket(record,snapshot()).also { rows[record]=it } }
            catch(failure:Throwable) { if(rows.isEmpty())local.remove();throw failure }
        }
        fun leave(ticket:Ticket<T>):Boolean {
            val rows=checkNotNull(local.get())
            check(rows[ticket.record]===ticket && ticket.depth>0)
            if(--ticket.depth>0)return false
            rows.remove(ticket.record)
            if(rows.isEmpty())local.remove()
            return true
        }
    }
}
