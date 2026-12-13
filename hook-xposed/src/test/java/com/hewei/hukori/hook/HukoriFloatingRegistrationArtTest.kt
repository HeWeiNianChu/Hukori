@file:Suppress("UNUSED_PARAMETER")
package com.hewei.hukori.hook

import android.content.*
import android.os.*
import android.util.*
import com.hewei.hukori.ipc.GenerationGate
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.*

/** Actual Android collections/looper, exclusively owned registrations with no outbound Binder. */
class HukoriFloatingRegistrationArtTest {
    @Before fun requiresArt() { assumeTrue(System.getProperty("java.vm.name") == "Dalvik") }
    class Dependency {
        @JvmField val mDependencies=ArrayMap<Class<*>,Any>()
        companion object { @JvmField var sDependency:Dependency?=null }
    }
    class Pending {
        val values=HashSet<kotlin.Pair<Int,Any>>()
        fun contains(user:Int,receiver:Any)=values.contains(user to receiver)
    }
    class Removal { @JvmField val pendingRemoval=Pending() }
    class Dispatcher(looper:Looper) {
        @JvmField val handler=OwnerHandler(this,looper)
        @JvmField val receiversByUser=SparseArray<User>()
        @JvmField val removalPendingStore=Removal()
    }
    class OwnerHandler(@JvmField val `this$0`:Dispatcher,looper:Looper):Handler(looper)
    class User(@JvmField val userId:Int,@JvmField val workerLooper:Looper) {
        @JvmField val actionsToActionsReceivers=ArrayMap<String,Action>()
    }
    class Action(@JvmField val userId:Int):BroadcastReceiver() {
        @JvmField val action=HukoriFloatingReply.ACTION
        @JvmField var registered=false
        @JvmField val receiverDatas=ArraySet<Data>()
        override fun onReceive(context:Context?,intent:Intent?) {}
    }
    class Data(@JvmField val receiver:BroadcastReceiver,@JvmField val filter:IntentFilter)
    private fun type(name:String):Class<*> = when(name) {
        "com.android.systemui.Dependency"->Dependency::class.java
        HukoriFloatingRegistration.DISPATCHER->Dispatcher::class.java
        HukoriFloatingRegistration.DISPATCHER+"\$handler\$1"->OwnerHandler::class.java
        HukoriFloatingRegistration.USER->User::class.java
        HukoriFloatingRegistration.ACTION->Action::class.java
        HukoriFloatingRegistration.DATA->Data::class.java
        "com.android.systemui.broadcast.PendingRemovalStore"->Removal::class.java
        "android.util.SparseSetArray"->Pending::class.java
        else->throw ClassNotFoundException(name)
    }
    @Test fun queuedRegistrationIsNotReadyUntilItsActualOwnerHasRegisteredTheReceiver() {
        val thread=HandlerThread("HukoriRegistrationFixture").apply {start()}
        val gate=GenerationGate()
        try {
            val dispatcher=Dispatcher(thread.looper)
            Dependency.sDependency=Dependency().apply { mDependencies[Dispatcher::class.java]=dispatcher }
            val registration=HukoriFloatingRegistration(::type)
            val receiver=object:BroadcastReceiver() {override fun onReceive(context:Context?,intent:Intent?) {error("never sent")} }
            assertThrows(ExecutionException::class.java) {registration.ready(receiver,10,gate)}
            val user=User(10,thread.looper);val action=Action(10)
            dispatcher.handler.post {
                user.actionsToActionsReceivers[HukoriFloatingReply.ACTION]=action
                dispatcher.receiversByUser.put(10,user)
                action.receiverDatas.add(Data(receiver,IntentFilter(HukoriFloatingReply.ACTION)))
            }
            assertThrows(ExecutionException::class.java) {registration.ready(receiver,10,gate)}
            dispatcher.handler.post {action.registered=true}
            registration.ready(receiver,10,gate)
            assertThrows(ExecutionException::class.java) {registration.ready(receiver,11,gate)}
            dispatcher.handler.post {dispatcher.removalPendingStore.pendingRemoval.values.add(10 to receiver)}
            assertThrows(ExecutionException::class.java) {registration.ready(receiver,10,gate)}
            assertEquals(0L,gate.active)
        } finally {
            Dependency.sDependency=null
            thread.quitSafely();thread.join(3000);assertFalse(thread.isAlive)
        }
    }
}
