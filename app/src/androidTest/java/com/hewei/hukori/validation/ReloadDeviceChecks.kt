package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.ShellRpcEndpoint
import com.hewei.hukori.store.UserStores
import com.hewei.hukori.store.proto.StoreProto as P
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Production endpoint lifecycle exercised exclusively inside our unprivileged test application. */
object ReloadDeviceChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == "com.hewei.hukori.editorcheck")
        val passed=JSONArray();val failed=JSONArray()
        fun test(name:String,block:()->Unit){try{block();passed.put(name)}catch(e:Throwable){failed.put(JSONObject().put("name",name).put("error",android.util.Log.getStackTraceString(e)))}}
        fun refuses(block:()->Unit){check(runCatching(block).isFailure){"Retired endpoint accepted work"}}
        val identity=HookPeerIdentity(Process.myUid(),Process.myPid(),Process.myUid()/100000,"owned",setOf("owned"))
        test("peer_acknowledges_retires_and_rejects_stale_channels_20_times") {
            repeat(20) {
                val gate=GenerationGate()
                val hub=HookPeerHub({identity},{_,_->},gate)
                try {
                    val channel=hub.connect(Binder())
                    check(!hub.canReload()) // v4 peers cannot acknowledge retirement.
                    var acknowledged=false
                    channel.registerLifecycleListener(object:IHukoriRuntimeLifecycle.Stub(){
                        override fun onRuntimeRetiring(generation:Long):Boolean {acknowledged=true;return true}
                    })
                    check(hub.canReload());check(channel.protocolVersion==Protocol.RUNTIME_VERSION)
                    channel.registerListener(object:IHukoriStoreListener.Stub(){override fun onStoreChanged(user:Int,generation:Long){}})
                    gate.pause();check(gate.active==0L)
                    refuses{hub.connect(Binder())}
                    refuses{channel.getPlan(P.Request.newBuilder().setVersion(1).build().toByteArray())}
                    hub.notifyRetiring();check(acknowledged&&hub.activeSessions==0)
                    gate.resume();refuses{channel.protocolVersion}
                }finally{hub.close();check(hub.awaitClosed(2000))}
            }
        }
        test("peer_refusal_preserves_existing_session") {
            val gate=GenerationGate();val hub=HookPeerHub({identity},{_,_->},gate)
            try {
                val channel=hub.connect(Binder())
                channel.registerLifecycleListener(object:IHukoriRuntimeLifecycle.Stub(){override fun onRuntimeRetiring(generation:Long)=false})
                gate.pause();refuses{hub.notifyRetiring()};gate.resume()
                check(hub.activeSessions==1&&channel.protocolVersion==Protocol.RUNTIME_VERSION)
                channel.close();check(hub.activeSessions==0)
            }finally{hub.close();check(hub.awaitClosed(2000))}
        }
        test("dead_peer_ack_does_not_block_retirement_after_app_update") {
            val gate=GenerationGate();val hub=HookPeerHub({identity},{_,_->},gate)
            try {
                val channel=hub.connect(Binder())
                channel.registerLifecycleListener(object:IHukoriRuntimeLifecycle.Stub(){
                    override fun onRuntimeRetiring(generation:Long):Boolean=throw DeadObjectException()
                })
                check(gate.pause());hub.notifyRetiring();check(hub.activeSessions==0)
            }finally{hub.close();check(hub.awaitClosed(2000))}
        }
        test("manager_without_runtime_listener_acknowledges_and_blocks_stale_discovery") {
            val repo=(runner.targetContext.applicationContext as com.hewei.hukori.HukoriApplication).repository
            check(repo.runtime.value==null)
            val original=repo.client!!.remote
            val oldRuntime=Binder()
            try {
                check(repo.retireRuntime(oldRuntime))
                check(repo.client==null&&repo.runtime.value==null)
                repo.connectStore(original.asBinder());repo.connect(oldRuntime)
                Thread.sleep(100)
                check(repo.client==null&&repo.runtime.value==null){"Retired endpoints were rediscovered"}
            }finally{
                // Owned fixture only: no live runtime endpoint is published here.
                repo.registerRuntime(oldRuntime,original.asBinder())
                val end=SystemClock.elapsedRealtime()+4000
                while(repo.connection.value!=com.hewei.hukori.data.StoreConnectionState.CONNECTED&&SystemClock.elapsedRealtime()<end)Thread.sleep(20)
                check(repo.client?.remote?.asBinder()==original.asBinder())
                check(repo.connection.value==com.hewei.hukori.data.StoreConnectionState.CONNECTED)
            }
        }
        test("store_retirement_keeps_committed_draft_and_rejects_direct_calls") {
            val root=File(runner.targetContext.filesDir,"reload-owned-${System.nanoTime()}")
            val users=UserStores(root);val gate=GenerationGate();val endpoint=StoreEndpoint(users,{identity.user},gate=gate)
            val client=StoreClient(endpoint,identity.user)
            try {
                client.commit(P.Mutation.newBuilder().addPuts(P.Entry.newBuilder().setDomain("draft").setKey("owned").setValue(com.google.protobuf.ByteString.copyFromUtf8("preserved"))).build())
                check(gate.pause()&&gate.active==0L&&endpoint.canReload())
                refuses{client.request("status")};refuses{endpoint.transportVersion}
                endpoint.close();check(endpoint.awaitClosed(2000));users.close()
                val nextUsers=UserStores(root);val nextEndpoint=StoreEndpoint(nextUsers,{identity.user})
                try{check(StoreClient(nextEndpoint,identity.user).entry("draft","owned")!!.value.toStringUtf8()=="preserved")}
                finally{nextEndpoint.close();check(nextEndpoint.awaitClosed(2000));nextUsers.close()}
            }finally{endpoint.close();users.close()}
        }
        test("manager_recovers_after_failed_store_generation") {
            val repo=(runner.targetContext.applicationContext as com.hewei.hukori.HukoriApplication).repository
            val original=repo.client!!.remote
            val bad=object:IHukoriStore.Stub(){
                override fun openGesture(id:String):ParcelFileDescriptor=error("owned retired generation")
                override fun commitGesture(mutation:ParcelFileDescriptor):ByteArray=error("owned retired generation")
                override fun request(bytes:ByteArray):ByteArray=error("owned retired generation")
                override fun registerClipboardListener(listener: com.hewei.hukori.ipc.IHukoriClipboardListener) {}
        override fun unregisterClipboardListener(listener: com.hewei.hukori.ipc.IHukoriClipboardListener) {}
        override fun openClipboard(id: String, kind: String): android.os.ParcelFileDescriptor = error("not supported in this fixture")
                override fun getTransportVersion():Int=2
                override fun openRule(bytes:ByteArray):ParcelFileDescriptor=error("owned retired generation")
                override fun registerListener(listener:IHukoriStoreListener){}
                override fun unregisterListener(listener:IHukoriStoreListener){}
            }
            val users=UserStores(File(runner.targetContext.filesDir,"reload-reconnect-${System.nanoTime()}"))
            val next=StoreEndpoint(users,{identity.user})
            val ready=java.util.concurrent.CountDownLatch(1)
            val replacement=object:IHukoriStore.Stub(){
                override fun openGesture(id:String)=next.openGesture(id)
                override fun commitGesture(mutation:ParcelFileDescriptor)=next.commitGesture(mutation)
                override fun request(bytes:ByteArray)=next.request(bytes)
                override fun registerClipboardListener(listener: com.hewei.hukori.ipc.IHukoriClipboardListener) {}
        override fun unregisterClipboardListener(listener: com.hewei.hukori.ipc.IHukoriClipboardListener) {}
        override fun openClipboard(id: String, kind: String): android.os.ParcelFileDescriptor = error("not supported in this fixture")
                override fun getTransportVersion()=next.transportVersion
                override fun openRule(bytes:ByteArray)=next.openRule(bytes)
                override fun registerListener(listener:IHukoriStoreListener){next.registerListener(listener);ready.countDown()}
                override fun unregisterListener(listener:IHukoriStoreListener){next.unregisterListener(listener)}
            }
            fun await(state:com.hewei.hukori.data.StoreConnectionState){
                val end=SystemClock.elapsedRealtime()+4000
                while(repo.connection.value!=state&&SystemClock.elapsedRealtime()<end)Thread.sleep(20)
                check(repo.connection.value==state){"Connection remained ${repo.connection.value}: ${repo.message.value}"}
            }
            try {
                repo.connectStore(bad);await(com.hewei.hukori.data.StoreConnectionState.READ_ONLY_CACHE)
                repo.connectStore(replacement)
                check(ready.await(4,java.util.concurrent.TimeUnit.SECONDS)){repo.message.value}
                check(repo.connection.value==com.hewei.hukori.data.StoreConnectionState.CONNECTED)
                repo.refreshStorageStatus();check(repo.client!!.remote===replacement)
            } finally {
                repo.connectStore(original.asBinder());await(com.hewei.hukori.data.StoreConnectionState.CONNECTED)
                next.close();check(next.awaitClosed(2000));users.close()
            }
        }
        test("generation_dispatchers_close_without_leaking_threads") {
            repeat(10) {
                val dispatchers=com.hewei.hukori.runtime.AndroidScriptDispatchers(true)
                try {
                    check(dispatchers.execute(ScriptThread.Default,com.hewei.hukori.runtime.RunToken()){Thread.currentThread().name}=="hukori-script-default")
                    check(dispatchers.execute(ScriptThread.IO,com.hewei.hukori.runtime.RunToken()){Thread.currentThread().name}=="hukori-script-io")
                    check(dispatchers.execute(ScriptThread.UI,com.hewei.hukori.runtime.RunToken()){Thread.currentThread().name}=="HukoriJS")
                } finally {dispatchers.close();check(dispatchers.awaitClosed(2000))}
            }
            check(Thread.getAllStackTraces().keys.none{it.isAlive&&(it.name.startsWith("hukori-script-")||it.name=="HukoriJS")})
        }
        test("shell_busy_refusal_result_drain_and_retirement") {
            val gate=GenerationGate();val shell=ShellRpcEndpoint({},3000,gate)
            try {
                val id=shell.start("printf hukori", "/system/bin/sh", true,2000)
                check(!shell.isIdleForReload())
                val deadline=SystemClock.elapsedRealtime()+3000
                var result:ShellReply
                do {result=Wire.json.decodeFromString(shell.poll(id));if(!result.done)Thread.sleep(10)}while(!result.done&&SystemClock.elapsedRealtime()<deadline)
                check(result.done&&result.out=="hukori"&&result.error==null){result.toString()}
                check(shell.isIdleForReload());gate.pause();refuses{shell.start("true","/system/bin/sh",true,2000)}
            }finally{shell.close();check(shell.awaitClosed(2000))}
        }
        val output=File(runner.targetContext.getExternalFilesDir(null),"reload-endpoints-${System.currentTimeMillis()}.json")
        output.writeText(JSONObject().put("passed",passed).put("failed",failed).toString(2))
        runner.finish(if(failed.length()==0)Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply{
            putInt("passed",passed.length());putInt("failed",failed.length());putString("failures",failed.toString());putString("resultFile",output.absolutePath)
        })
    }
}
