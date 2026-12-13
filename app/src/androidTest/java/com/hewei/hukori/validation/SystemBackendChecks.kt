package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Process
import com.google.protobuf.ByteString
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import org.json.JSONObject

/** Only the authorized observation-only isInteractive method; no runtime injection or reboot. */
object SystemBackendChecks {
    private class ProbeClient(val remote:IHukoriStore,val user:Int){
        fun request(operation:String,configure:P.Request.Builder.()->Unit={}):P.Response {
            val q=P.Request.newBuilder().setVersion(1).setUserId(user).setOperation(operation).apply(configure).build()
            val response=P.Response.parseFrom(remote.request(q.toByteArray()));check(response.error.isEmpty()){response.message};return response
        }
        fun commit(mutation:P.Mutation)=request("commit"){this.mutation=mutation}.commit
        fun entry(domain:String,key:String)=request("entry"){this.domain=domain;this.key=key}.entriesList.firstOrNull()
        fun rule(id:String)=request("rule"){this.id=id}.payload
    }
    @JvmStatic fun run(runner:Instrumentation) {
        val id="hukori-system-review-${java.util.UUID.randomUUID()}";var client:ProbeClient?=null;var created=false;var passed=0;var failure:Throwable?=null
        try {
            val context=runner.targetContext
            val readyUntil=android.os.SystemClock.elapsedRealtime()+35000
            while(android.os.SystemClock.elapsedRealtime()<readyUntil){val b=context.contentResolver.call(android.net.Uri.parse("content://${Wire.AUTHORITY}"),Protocol.CONNECT,null,null)
                if(ServiceDiscovery.find(ServiceDiscovery.RUNTIME)!=null||b?.getBinder(Protocol.BINDER)!=null)break;Thread.sleep(500)}
            val store=ServiceDiscovery.find(ServiceDiscovery.STORE) ?: context.contentResolver.call(android.net.Uri.parse("content://${Wire.AUTHORITY}"),Protocol.CONNECT,null,null)?.getBinder(Protocol.STORE_BINDER)
            val runtime=ServiceDiscovery.find(ServiceDiscovery.RUNTIME) ?: context.contentResolver.call(android.net.Uri.parse("content://${Wire.AUTHORITY}"),Protocol.CONNECT,null,null)?.getBinder(Protocol.BINDER)
            check(store!=null&&runtime!=null){"backend_not_active"}
            val peer=IHukoriRuntime.Stub.asInterface(runtime);client=ProbeClient(IHukoriStore.Stub.asInterface(store),Process.myUid()/100000)
            fun checkCase(name:String,work:()->Unit){work();passed++;runner.sendStatus(0,Bundle().apply{putString("test",name);putString("result","PASS")})}
            checkCase("system_backend_identity"){val state=JSONObject(peer.state);check(state.getString("environment")=="system_server");check(state.getInt("api")>=102)}
            checkCase("settings_and_system_keystore"){val entries=listOf(
                P.Entry.newBuilder().setDomain("verification").setKey(id).setValue(ByteString.copyFromUtf8("owned-setting")).build(),
                P.Entry.newBuilder().setDomain("verification").setKey("$id-secret").setSecret(true).setValue(ByteString.copyFromUtf8("owned-secret")).build())
                check(client!!.commit(P.Mutation.newBuilder().addAllPuts(entries).build()).durable);entries.forEach{check(client!!.entry(it.domain,it.key)==it)}
            }
            val rule=RuleDefinition(id=id,name="Hukori 系统只读观察验证",enabled=true,actions=listOf(ScriptNode(id="$id-action",source="true;",timeoutMs=1000)))
            var executions=emptySet<String>()
            checkCase("observe_isInteractive_after"){
                check(client!!.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build()).durable);created=true
                val power=context.getSystemService(android.os.PowerManager::class.java)
                val deadline=android.os.SystemClock.elapsedRealtime()+15000
                while(android.os.SystemClock.elapsedRealtime()<deadline){power.isInteractive;Thread.sleep(250)
                    val records=org.json.JSONArray(peer.records);executions=(0 until records.length()).map{records.getJSONObject(it)}.filter{it.optString("ruleId")==id}.map{it.getString("id")}.toSet()
                    if(executions.isNotEmpty())break
                }
                check(executions.isNotEmpty()){"no_framework_event_observed"}
            }
            checkCase("disable_stops_events"){
                client!!.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule.copy(enabled=false))).build());Thread.sleep(1500)
                fun ids():Set<String>{val all=org.json.JSONArray(peer.records);return (0 until all.length()).map{all.getJSONObject(it)}.filter{it.optString("ruleId")==id}.map{it.getString("id")}.toSet()}
                val before=ids();repeat(5){context.getSystemService(android.os.PowerManager::class.java).isInteractive;Thread.sleep(100)};Thread.sleep(500);check(ids()==before)
            }
            checkCase("delete_owned_rule"){client!!.commit(P.Mutation.newBuilder().addDeletes(id).build());created=false;check(runCatching{client!!.rule(id)}.isFailure)}
        }catch(e:Throwable){failure=e}
        finally{client?.let{c->runCatching{val m=P.Mutation.newBuilder();if(created)m.addDeletes(id)
            m.addRemoves(P.Entry.newBuilder().setDomain("verification").setKey(id)).addRemoves(P.Entry.newBuilder().setDomain("verification").setKey("$id-secret"));c.commit(m.build())}.onFailure{if(failure==null)failure=it}}}
        runner.finish(if(failure==null)Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply{
            putString("stream","HUKORI_SYSTEM passed=$passed failed=${if(failure==null)0 else 1}");failure?.let{putString("stack",android.util.Log.getStackTraceString(it))}
        })
    }
}
