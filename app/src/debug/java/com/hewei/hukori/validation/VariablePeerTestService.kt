package com.hewei.hukori.validation

import android.app.Service
import android.content.Intent
import android.os.*
import com.hewei.hukori.hook.SystemVariables
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import java.io.File

/** Debug-only endpoint in a second owned process. Cannot run in the formal package. */
class VariablePeerTestService:Service() {
    private lateinit var stores:UserStores
    private lateinit var variables:SystemVariables
    private lateinit var hub:HookPeerHub
    override fun onCreate() {
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            runCatching { File(cacheDir,"dictionary-peer-failure.txt").appendText(error.stackTraceToString()) }
            error.printStackTrace(System.err)
            Runtime.getRuntime().halt(2)
        }
        super.onCreate();check(packageName in setOf("com.hewei.hukori.variables.editorcheck","com.hewei.hukori.dictionary.editorcheck"))
        stores=UserStores(File(cacheDir,"peer-${java.util.UUID.randomUUID()}"));variables=SystemVariables(stores){_,_->}
        stores.get(0).store.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(RuleDefinition(id="peer-a",hook=null)))
            .addUpserts(RuleCodec.encode(RuleDefinition(id="peer-b",hook=null))).build())
        variables.registry(0).let { r -> r.create(r.global,"peer_paged_dictionary",VariableKind.DICTIONARY,(0 until 1000).associate{"key$it" to "x".repeat(256)}) }
        hub=HookPeerHub(::authenticateCaller,{_,_->},variables={u,q->variables.request(u,q,false)})
        hub.publish(1,0,listOf(HookPlanOwner("trigger-a",1,HookSpec(packageName=packageName,processName=packageName),commandId="peer-a")))
    }
    // HookPeerHub.connect invokes this synchronously from onTransact, never onCreate.
    private fun authenticateCaller(): HookPeerIdentity {
        val uid=Binder.getCallingUid()
        check(uid==Process.myUid())
        return HookPeerIdentity(uid,Binder.getCallingPid(),0,packageName,setOf(packageName))
    }
    override fun onBind(intent:Intent)=object:Binder() {
        override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean {
            if(code!=FIRST_CALL_TRANSACTION)return super.onTransact(code,data,reply,flags)
            data.enforceInterface("hukori.owned.variables")
            val peer=hub.connect(requireNotNull(data.readStrongBinder()))
            requireNotNull(reply).writeNoException();reply.writeStrongBinder(peer.asBinder());reply.writeInt(Process.myPid());return true
        }
    }
    override fun onDestroy(){hub.close();variables.close();stores.close();super.onDestroy()}
}
