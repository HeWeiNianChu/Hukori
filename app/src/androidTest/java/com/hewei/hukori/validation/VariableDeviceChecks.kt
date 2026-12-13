package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.ServiceConnection
import android.content.ComponentName
import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import com.google.protobuf.ByteString
import com.hewei.hukori.MainActivity
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.hook.SystemVariables
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.HukoriAppTheme
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Only this task's isolated application and data. No system runtime connection or Hook changes. */
object VariableDeviceChecks {
    @JvmStatic fun run(runner:Instrumentation) {
        check(runner.targetContext.packageName in setOf("com.hewei.hukori.variables.editorcheck","com.hewei.hukori.dictionary.editorcheck"))
        val directory=File(runner.targetContext.getExternalFilesDir(null),"variables-${System.currentTimeMillis()}").apply{mkdirs()}
        val root=File(runner.targetContext.cacheDir,"variable-store-${UUID.randomUUID()}")
        var stores=UserStores(root)
        var variables=SystemVariables(stores){_,_->}
        fun endpoint()=StoreEndpoint(stores,{0},parallel=true,variableRequest={u,q->variables.request(u,q)},
            variableCommit=variables::commit,flushVariables=variables::flush,resetVariables=variables::reset)
        var endpoint=endpoint();var client=StoreClient(endpoint,0)
        val results=ArrayList<String>();var activity:MainActivity?=null
        fun test(name:String,block:()->Unit){block();results+="PASS $name";runner.sendStatus(0,Bundle().apply{putString("test",name);putString("result","PASS")})}
        fun save(rule:RuleDefinition)=client.commit(P.Mutation.newBuilder().addUpserts(RuleCodec.encode(rule)).build())
        fun ui(block:()->Unit){var failure:Throwable?=null;runner.runOnMainSync{try{block()}catch(e:Throwable){failure=e}};failure?.let{throw it}}
        try {
            val a=RuleDefinition(id=UUID.randomUUID().toString(),name="A",hook=null,parameters=mapOf("seed" to "initial"))
            val b=a.copy(id=UUID.randomUUID().toString(),name="B")
            test("command_scope_seed_edit_and_durable_generation") {
                val result=save(a);check(result.durable && result.generation==stores.get(0).store.generation());save(b)
                client.variables(VariableRequest("set",a.id,"seed",value=VariableValue("live")))
                save(a.copy(description="edited"))
                check(client.variables(VariableRequest("read",a.id,"seed")).values.getValue("seed").scalar=="live")
                check(client.variables(VariableRequest("read",b.id,"seed")).values.getValue("seed").scalar=="initial")
            }
            val types=mapOf("text" to VariableValue("中文"),"texts" to VariableValue(items=listOf("a","b")),
                "int" to VariableValue(Long.MAX_VALUE.toString(),type=VariableType.INT64),
                "ints" to VariableValue(items=listOf(Long.MIN_VALUE.toString(),"0",Long.MAX_VALUE.toString()),type=VariableType.INT64),
                "bool" to VariableValue("true",type=VariableType.BOOLEAN),"bools" to VariableValue(items=listOf("true","false"),type=VariableType.BOOLEAN),
                "dictionary" to VariableValues.encode(VariableKind.DICTIONARY,mapOf("large" to Long.MAX_VALUE,"mixed" to listOf(true,null,mapOf("n" to 7L)))),
                "object" to VariableValue(type=VariableType.OBJECT,isSet=false),"secret" to VariableValue("private",secret=true))
            test("eight_types_and_secret_survive_reopen") {
                types.forEach{(name,value)->client.variables(VariableRequest("define",name=name,value=value,createOnly=true))}
                endpoint.close();variables.close();stores.close()
                stores=UserStores(root);variables=SystemVariables(stores){_,_->};endpoint=endpoint();client=StoreClient(endpoint,0)
                check(client.variables(VariableRequest("list",limit=200)).values==types)
                check(stores.get(0).store.entry("globals","secret")!!.secret)
                check(client.variables(VariableRequest("read",a.id,"seed")).values.getValue("seed").scalar=="live")
            }
            test("replayed_commit_does_not_overwrite_newer_live_value") {
                val m=P.Mutation.newBuilder().setRequestId(UUID.randomUUID().toString()).addPuts(P.Entry.newBuilder().setDomain("globals").setKey("replay")
                    .setValue(ByteString.copyFromUtf8(Wire.json.encodeToString(VariableValue("first"))))).build()
                client.commit(m);client.variables(VariableRequest("set",name="replay",value=VariableValue("latest")));client.commit(m)
                check(client.variables(VariableRequest("read",name="replay")).values.getValue("replay").scalar=="latest")
            }
            test("deleted_parameter_does_not_reseed_and_old_handle_is_revoked") {
                client.variables(VariableRequest("delete",a.id,"seed"));variables.close();variables=SystemVariables(stores){_,_->}
                // Endpoint captures the service instance in commit/reset method references: recreate it after restart.
                endpoint.close();endpoint=endpoint();client=StoreClient(endpoint,0)
                check(client.variables(VariableRequest("list",a.id)).values.isEmpty())
                val old=variables.command(0,a.id);val registry=variables.registry(0)
                client.commit(P.Mutation.newBuilder().addDeletes(a.id).build())
                check(runCatching{registry.create(old,"stale",VariableKind.STRING,"bad")}.isFailure)
                save(a.copy(parameters=mapOf("seed" to "new")))
                check(client.variables(VariableRequest("read",a.id,"seed")).values.getValue("seed").scalar=="new")
            }
            test("shared_object_cleanup_is_once_and_failure_stays_visible") {
                val r=variables.registry(0);val scope=variables.command(0,a.id);val closes=AtomicInteger();val value=AutoCloseable{closes.incrementAndGet()}
                r.create(r.global,"shared",VariableKind.OBJECT,value);r.create(scope,"shared",VariableKind.OBJECT,value)
                r.delete(r.global,"shared");check(closes.get()==0)
                r.delete(scope,"shared");check(r.awaitCleanup());check(closes.get()==1 && !r.hasObjects())
                r.create(r.global,"bad",VariableKind.OBJECT,Any(),cleanup={error("expected_cleanup_error")});r.delete(r.global,"bad")
                check(r.awaitCleanup());check(client.variables(VariableRequest("list")).status.cleanupErrors["bad"]=="expected_cleanup_error")
            }
            test("dictionary_key_updates_preserve_other_objects_and_metadata") {
                val r=variables.registry(0);val closed=AtomicInteger();val obj=AutoCloseable{closed.incrementAndGet()}
                r.create(r.global,"dictionary_live",VariableKind.DICTIONARY,mapOf("objects" to listOf(obj,obj),"text" to "old"))
                val revision=r.dictionary(r.global,"dictionary_live").revision
                client.variables(VariableRequest("dictionary.setEntry",name="dictionary_live",key="text",entry=DictionaryValues.encode("new"),expectedRevision=revision))
                check(closed.get()==0 && r.objectCount()==1)
                check(runCatching{client.variables(VariableRequest("dictionary.setEntry",name="dictionary_live",key="text",entry=DictionaryValues.encode("stale"),expectedRevision=revision))}.isFailure)
                val page=client.variables(VariableRequest("dictionary.entries",name="dictionary_live"))
                val objects=page.entries.getValue("objects").items
                check(objects.all{it.isSet && it.instance==null && it.objectClass.isNotEmpty()})
                check(client.variables(VariableRequest("dictionary.keys",name="dictionary_live",limit=1)).next=="objects")
                client.variables(VariableRequest("dictionary.deleteEntry",name="dictionary_live",key="objects"))
                check(r.awaitCleanup() && closed.get()==1)
                client.variables(VariableRequest("delete",name="dictionary_live"))
            }
            test("backup_restore_and_clear_revoke_old_caches_without_deadlock") {
                client.variables(VariableRequest("set",name="text",value=VariableValue("backup")));client.request("backup")
                client.variables(VariableRequest("set",name="text",value=VariableValue("dirty")))
                val old=variables.registry(0).global
                client.request("restore"){key="RESTORE_HUKORI_BACKUP"}
                check(client.variables(VariableRequest("read",name="text")).values.getValue("text").scalar=="backup")
                check(runCatching{variables.registry(0).set(old,"text","stale")}.isFailure)
                client.request("clear"){key="DELETE_HUKORI_SYSTEM_DATA"}
                check(client.variables(VariableRequest("list")).values.isEmpty())
            }
            test("js_mvel_aliases_exact_integer_and_retained_closures") {
                RuntimeSession(runner.targetContext).use{session->
                    fun execute(source:String,language:Language=Language.JS,owner:String="script"):ExecutionRecord {
                        val id=session.execute(Wire.json.encodeToString(RuleDefinition(id=owner,hook=null,actions=listOf(ScriptNode(source=source,language=language)))))
                        val until=SystemClock.elapsedRealtime()+10000
                        while(SystemClock.elapsedRealtime()<until) {
                            val record=Wire.json.decodeFromString<List<ExecutionRecord>>(session.recordsJson()).firstOrNull{it.id==id}
                            if(record!=null && record.status!=RunStatus.RUNNING){check(record.status==RunStatus.SUCCESS){record.toString()};return record}
                            SystemClock.sleep(10)
                        };error("Script timeout")
                    }
                    execute("if(hukori !== shortx) throw 'alias'; hukori.createGlobalVar('large','Int',9007199254740993n); hukori.createGlobalVar('cleaned','Int',0n); hukori.createCommandParam('saved','Object'); hukori.setCommandObject('saved',{count:2,inc:function(){return ++this.count;}},function(o){hukori.updateGlobalVar('cleaned','Plus1');});")
                    check(execute("hukori.getGlobalVar('large') + 1n").steps.last().output["jsRet"]=="9007199254740994")
                    check(execute("hukori.getCommandParam('saved').inc()").steps.last().output["jsRet"]=="3")
                    execute("if(hukori.callObjectMethod(hukori.getCommandParam('saved'),'inc',[]) != 4) throw new RuntimeException('MVEL');",Language.MVEL)
                    check(execute("hukori.hasCommandParam('saved')",owner="other").steps.last().output["jsRet"]=="false")
                    execute("hukori.deleteCommandParam('saved'); hukori.awaitObjectCleanup(2000);")
                    check(execute("hukori.getGlobalVar('cleaned')").steps.last().output["jsRet"]=="1")
                }
            }
            test("android_lookup_percentiles_and_object_cycles") {
                for(size in listOf(10,1000,10000))VariableRegistry().use{r->
                    repeat(size){r.create(r.global,"v$it",VariableKind.INT,it.toLong())};val key="v${size-1}"
                    repeat(20000){r.cell(r.global,key)}
                    val samples=LongArray(10000)
                    for(i in samples.indices){val start=System.nanoTime();val v=r.cell(r.global,key)!!.value;samples[i]=System.nanoTime()-start;check(v==(size-1).toLong())}
                    samples.sort();val row="ANDROID_LOOKUP size=$size n=10000 p50ns=${samples[5000]} p95ns=${samples[9500]} p99ns=${samples[9900]}"
                    results+=row;runner.sendStatus(0,Bundle().apply{putString("benchmark",row)})
                    repeat(10000){r.create(r.global,"cycle",VariableKind.OBJECT,Any());r.delete(r.global,"cycle")}
                    check(r.objectCount()==0 && !r.hasObjects())
                }
            }
            test("dictionary_key_percentiles_and_allocation") {
                for(size in listOf(10,1000,10000))VariableRegistry().use{r->
                    r.create(r.global,"dictionary",VariableKind.DICTIONARY,(0 until size).associate{"k$it" to it.toLong()})
                    val key="k${size-1}";val node=DictionaryValues.encode(1L)
                    repeat(10000){r.dictionaryEntry(r.global,"dictionary",key);r.setDictionaryEntry(r.global,"dictionary",key,node)}
                    val beforeNode=r.dictionaryEntry(r.global,"dictionary","k0")
                    for(write in listOf(false,true)) {
                        val samples=LongArray(5000)
                        val allocationBefore=android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
                        for(i in samples.indices) {
                            val start=System.nanoTime()
                            if(write)r.setDictionaryEntry(r.global,"dictionary",key,node)else r.dictionaryEntry(r.global,"dictionary",key)
                            samples[i]=System.nanoTime()-start
                        }
                        val allocationAfter=android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
                        samples.sort()
                        val bytes=if(allocationBefore!=null && allocationAfter!=null)(allocationAfter-allocationBefore)/samples.size else -1L
                        val row="DICTIONARY_${if(write)"WRITE" else "READ"} size=$size n=${samples.size} p50ns=${samples[2500]} p95ns=${samples[4750]} p99ns=${samples[4950]} processAllocatedBytesPerOp=$bytes"
                        results+=row;runner.sendStatus(0,Bundle().apply{putString("benchmark",row)})
                    }
                    check(beforeNode===r.dictionaryEntry(r.global,"dictionary","k0"))
                }
            }
            test("command_edits_do_not_conflict_with_live_parameters_and_exports_keep_deletions") {
                val repo=(runner.targetContext.applicationContext as HukoriApplication).repository
                val until=SystemClock.elapsedRealtime()+10000
                while(!repo.publish()){check(SystemClock.elapsedRealtime()<until);SystemClock.sleep(50)}
                val rule=RuleDefinition(id=UUID.randomUUID().toString(),name="param-edit",hook=null,parameters=mapOf("legacy" to "seed"))
                repo.save(rule);val baseline=repo.getRule(rule.id);val session=repo.edits.open(rule.id,baseline,true)
                session.update(baseline.copy(name="new title"))
                repo.variableRequest(VariableRequest("delete",rule.id,"legacy"))
                repo.variableRequest(VariableRequest("define",rule.id,"latest",value=VariableValue("current")))
                kotlinx.coroutines.runBlocking{session.commit()}
                val saved=repo.getRule(rule.id);check(saved.name=="new title" && saved.parameters.isEmpty())
                check(saved.commandParameters==mapOf("latest" to VariableValue("current")))
                val copy=saved.duplicate();repo.save(copy);check(repo.variablePage(copy.id).values==saved.commandParameters)
                repo.deleteRules(setOf(rule.id,copy.id))
            }
            test("real_cross_process_latest_reads_and_peer_owner_validation") {
                var binder:IBinder?=null;val ready=java.util.concurrent.CountDownLatch(1)
                val connection=object:ServiceConnection{
                    override fun onServiceConnected(name:ComponentName,service:IBinder){binder=service;ready.countDown()}
                    override fun onServiceDisconnected(name:ComponentName){}
                }
                check(runner.targetContext.bindService(Intent().setClassName(runner.targetContext.packageName,"com.hewei.hukori.validation.VariablePeerTestService"),connection,Context.BIND_AUTO_CREATE))
                try {
                    check(ready.await(8,java.util.concurrent.TimeUnit.SECONDS))
                    val request=Parcel.obtain();val reply=Parcel.obtain();val lifetime=Binder()
                    val peer=try{request.writeInterfaceToken("hukori.owned.variables");request.writeStrongBinder(lifetime)
                        check(binder!!.transact(IBinder.FIRST_CALL_TRANSACTION,request,reply,0));reply.readException()
                        IHukoriHookPeer.Stub.asInterface(reply.readStrongBinder()).also{check(reply.readInt()!=android.os.Process.myPid())}
                    }finally{request.recycle();reply.recycle()}
                    try {
                        check(peer.protocolVersion>=14)
                        val api=RemoteVariablesApi("peer-a","trigger-a",{0}){peer.variables(it)}
                        val frame=VariableInvocation.Frame("peer-a",0,RunToken(),Language.MVEL)
                        VariableInvocation.enter(frame){
                            api.createGlobalVar("latest","Int",Long.MAX_VALUE);check(api.getGlobalVar("latest")==Long.MAX_VALUE)
                            api.setGlobalVar("latest",7L);check(api.getGlobalVar("latest")==7L)
                            check(api.hasGlobalVar("peer_paged_dictionary") && api.isGlobalVarSet("peer_paged_dictionary"))
                            check(api.describeGlobalVar("peer_paged_dictionary")!!.entryCount==1000)
                            val paged=api.getGlobalVar("peer_paged_dictionary") as Map<*,*>
                            check(paged.size==1000 && paged["key999"]=="x".repeat(256))
                            api.deleteGlobalVar("peer_paged_dictionary")
                            api.createGlobalVar("peer_dictionary","Dictionary",mapOf("n" to Long.MAX_VALUE,"mixed" to listOf(true,null)))
                            check(api.getGlobalDictionaryValue("peer_dictionary","n")==Long.MAX_VALUE)
                            api.setGlobalDictionaryValue("peer_dictionary","n",9L)
                            check(api.compareGlobalDictionaryValue("peer_dictionary","n","GreaterThan",8L))
                            check(api.listGlobalDictionaryKeys("peer_dictionary")==listOf("mixed","n"))
                            api.removeGlobalDictionaryValue("peer_dictionary","mixed")
                            check(api.sizeGlobalDictionary("peer_dictionary")==1)
                            api.deleteGlobalVar("peer_dictionary")
                            api.createCommandParam("private","String","a");check(api.getCommandParam("private")=="a")
                            check(api.listGlobalVarNames()==listOf("latest"))
                            val times=LongArray(100)
                            for(i in times.indices){val start=System.nanoTime();check(api.getGlobalVar("latest")==7L);times[i]=System.nanoTime()-start}
                            times.sort();val line="PEER_READ n=100 p50ns=${times[50]} p95ns=${times[95]} p99ns=${times[99]}";results+=line;runner.sendStatus(0,Bundle().apply{putString("benchmark",line)})
                        }
                        check(runCatching{peer.variables(Wire.json.encodeToString(VariableRequest("read",owner="peer-b",name="private",hookOwner="trigger-a")).toByteArray())}.isFailure)
                        check(runCatching{peer.variables(Wire.json.encodeToString(VariableRequest("read",name="latest",hookOwner="unknown")).toByteArray())}.isFailure)
                        check(runCatching{peer.variables(Wire.json.encodeToString(VariableRequest("set",name="latest",value=VariableValue("9",type=VariableType.INT64),deadlineNanos=System.nanoTime()-1,hookOwner="trigger-a")).toByteArray())}.isFailure)
                        VariableInvocation.enter(frame){check(api.getGlobalVar("latest")==7L);api.flushVariables()}
                    }finally{peer.close()}
                }finally{runner.targetContext.unbindService(connection)}
            }
            test("global_manager_types_save_edit_clear_delete") {
                val app=runner.targetContext.applicationContext as HukoriApplication;val repo=app.repository
                val until=SystemClock.elapsedRealtime()+10000
                while(!repo.publish()){check(SystemClock.elapsedRealtime()<until);SystemClock.sleep(50)}
                activity=runner.startActivitySync(Intent(runner.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                ui{val vm=HukoriViewModel(app);activity!!.setContent{HukoriAppTheme{VariableManagerPage(vm,null,{})}}}
                fun root():AccessibilityNodeInfo? {
                    if(android.os.Build.VERSION.SDK_INT>=34)runner.uiAutomation.clearCache()
                    return runner.uiAutomation.rootInActiveWindow?.takeIf{it.packageName?.toString()==runner.targetContext.packageName}
                }
                fun find(node:AccessibilityNodeInfo?,text:String):AccessibilityNodeInfo? {
                    if(node==null)return null
                    if(node.isVisibleToUser && (node.text?.toString()==text || node.contentDescription?.toString()==text))return node
                    repeat(node.childCount){find(node.getChild(it),text)?.let{return it}};return null
                }
                fun await(text:String):AccessibilityNodeInfo {val end=SystemClock.elapsedRealtime()+7000;while(SystemClock.elapsedRealtime()<end){find(root(),text)?.let{return it};SystemClock.sleep(60)};error("Missing UI: $text")}
                fun click(text:String){var node=await(text);while(!node.isClickable)node=requireNotNull(node.parent);check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK));SystemClock.sleep(180)}
                fun inputs(node:AccessibilityNodeInfo?):List<AccessibilityNodeInfo> = if(node==null)emptyList()else (if(node.isEditable&&node.isVisibleToUser)listOf(node)else emptyList())+(0 until node.childCount).flatMap{inputs(node.getChild(it))}
                fun text(field:AccessibilityNodeInfo,value:String){check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply{putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value)}));SystemClock.sleep(150)}
                fun awaitInputs(minimum:Int=2):List<AccessibilityNodeInfo>{val end=SystemClock.elapsedRealtime()+5000;while(SystemClock.elapsedRealtime()<end){val list=inputs(root());if(list.size>=minimum)return list;SystemClock.sleep(60)};error("Editable fields did not reappear")}
                for(name in listOf("ui_integer","ui_dictionary"))if(name in repo.variablePage().values)repo.variableRequest(VariableRequest("delete",name=name))
                fun awaitEditorClosed(){val end=SystemClock.elapsedRealtime()+5000;while(find(root(),"保存")!=null){check(SystemClock.elapsedRealtime()<end);SystemClock.sleep(60)};runner.waitForIdleSync()}
                click("添加变量");click("类型")
                for(kind in VariableKind.entries)await(kind.label)
                click("Int");val fields=awaitInputs();text(fields.first(),"ui_integer");text(fields.last(),"9007199254740993");click("保存");awaitEditorClosed()
                await("ui_integer");check(repo.variablePage().values.getValue("ui_integer").scalar=="9007199254740993")
                click("ui_integer");val edit=awaitInputs();text(edit.last(),"7");click("保存");awaitEditorClosed();await("ui_integer")
                val savedUntil=SystemClock.elapsedRealtime()+5000
                while(repo.variablePage().values["ui_integer"]?.scalar!="7"){check(SystemClock.elapsedRealtime()<savedUntil);SystemClock.sleep(50)}
                click("清空");SystemClock.sleep(350);check(!repo.variablePage().values.getValue("ui_integer").isSet)
                runner.uiAutomation.takeScreenshot()?.let{bitmap->File(directory,"global-manager.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()}
                click("删除");click("删除");SystemClock.sleep(350);check("ui_integer" !in repo.variablePage().values)
                click("添加变量");click("类型");click("Dictionary")
                val dictFields=awaitInputs();text(dictFields.first(),"ui_dictionary");text(dictFields.last(),"{\"message\":\"initial\",\"mixed\":[1,true,null]}")
                click("保存");awaitEditorClosed();click("ui_dictionary");await("字典 / ui_dictionary")
                click("message");val entryFields=awaitInputs(1);text(entryFields.last(),"edited");click("保存");awaitEditorClosed()
                check(repo.variableRequest(VariableRequest("dictionary.getEntry",name="ui_dictionary",key="message")).entry!!.scalar=="edited")
                click("添加条目");val newFields=awaitInputs();text(newFields.first(),"alpha_object");click("类型");click("OBJECT");click("保存");awaitEditorClosed()
                val declaration=repo.variableRequest(VariableRequest("dictionary.getEntry",name="ui_dictionary",key="alpha_object")).entry!!
                check(declaration.kind==DictionaryKind.OBJECT && !declaration.isSet)
                runner.uiAutomation.takeScreenshot()?.let{bitmap->File(directory,"dictionary-manager.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()}
                click("删除条目");click("删除");SystemClock.sleep(350)
                check(!repo.variableRequest(VariableRequest("dictionary.getEntry",name="ui_dictionary",key="alpha_object")).result)
                repo.variableRequest(VariableRequest("delete",name="ui_dictionary"))
            }
            File(directory,"results.txt").writeText(results.joinToString("\n"))
            runner.finish(Activity.RESULT_OK,Bundle().apply{putInt("passed",results.count{it.startsWith("PASS")});putInt("failed",0);putString("artifacts",directory.path)})
        }catch(error:Throwable){runner.uiAutomation.takeScreenshot()?.let{b->File(directory,"failure.png").outputStream().use{b.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};b.recycle()};File(directory,"failure.txt").writeText(error.stackTraceToString());File(directory,"results.txt").writeText(results.joinToString("\n"));runner.finish(Activity.RESULT_CANCELED,Bundle().apply{putString("failure",error.stackTraceToString());putString("artifacts",directory.path)})}
        finally{activity?.let{runner.runOnMainSync{it.finish()}};endpoint.close();runCatching{variables.close()};stores.close()}
    }
}
