package com.hewei.hukori.validation

import android.app.Instrumentation
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import com.hewei.hukori.data.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Isolated preferences and an owned Binder stub. Never binds to the device's Hook runtime. */
object LibraryDeviceChecks {
    @JvmStatic fun run(runner: Instrumentation) = runBlocking {
        val real = runner.targetContext
        val ownedFiles=File(real.cacheDir,"backend-verification-${java.util.UUID.randomUUID()}").apply{mkdirs()}
        val isolated = object : ContextWrapper(real) {
            override fun createDeviceProtectedStorageContext(): Context = this
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String,mode: Int): SharedPreferences = real.getSharedPreferences("ui-verification-$name",mode)
            override fun getFilesDir(): File = ownedFiles
        }
        isolated.getSharedPreferences("hukori-store",0).edit().clear().commit()
        File(isolated.cacheDir,"execution-history-cache.json").delete()
        val repo = Repository(isolated,connectFramework = false)
        var passed = 0
        suspend fun checkCase(name: String,block: suspend ()->Unit) {
            block(); passed++; runner.sendStatus(0,Bundle().apply { putString("test",name); putString("result","PASS") })
        }
        val fake = FakeRuntime()
        repo.runtime.value = fake
        val observer = repo.executions.observe()
        var dynamicId: String? = null
        try {
            checkCase("android_prepared_rule_and_template_pattern") {
                com.hewei.hukori.runtime.RuleEngine("owned-android").use{engine->
                    val prepared=Samples.command().copy(id="prepared-android",actions=listOf(ScriptNode(id="static",source="1+2;"),ScriptNode(id="template",source="'{jsRet}';")))
                    engine.prepareRule(prepared);val execution=engine.run(prepared)
                    withTimeout(5000){while(engine.running().contains(execution))delay(20)}
                    check(engine.executionRecords(listOf(execution)).single().status==RunStatus.SUCCESS)
                }
            }
            checkCase("all_icon_paths_construct") {
                val icons = com.hewei.hukori.ui.icons.IconRegistry.entries
                check(icons.size == 7242)
                icons.forEach { check(it.vector().viewportWidth > 0) }
            }
            checkCase("empty_collection_rename_members_and_delete") {
                val group = CommandCollection(name="verification",command=true)
                repo.saveCollection(group)
                val rule = Samples.command().duplicate().copy(group=group.name)
                repo.save(rule)
                repo.saveCollection(group.copy(name="renamed"))
                check(repo.snapshot.value.rules.first { it.id==rule.id }.group=="renamed")
                repo.deleteCollection(group.id)
                check(repo.snapshot.value.rules.first { it.id==rule.id }.group.isBlank())
                repo.save(rule.copy(group="implicit"))
                val implicit=repo.collections.value.first { it.name=="implicit" }
                repo.saveCollection(implicit.copy(name="implicit-renamed"))
                check(repo.snapshot.value.rules.first { it.id==rule.id }.group=="implicit-renamed")
                repo.deleteCollection(implicit.id)
            }
            checkCase("variables_edit_and_collision") {
                repo.editVariable(null,"answer",VariableValue("42",type=VariableType.INT64))
                repo.editVariable("answer","answer2",VariableValue(items=listOf("true","false"),type=VariableType.BOOLEAN))
                check("answer" !in repo.snapshot.value.globals)
                check(runCatching { repo.editVariable(null,"answer2",VariableValue()) }.isFailure)
                repo.deleteVariable("answer2"); check("answer2" !in repo.snapshot.value.globals)
            }
            val rule=Samples.command().duplicate().copy(name="Hukori UI verification",conditions=emptyList(),actions=emptyList())
            repo.save(rule)
            checkCase("share_import_roundtrip_atomic") {
                val preview=CommandTransfer.materialize(CommandTransfer.parse(CommandTransfer.export(listOf(rule))))
                repo.importRules(preview.rules)
                check(repo.snapshot.value.rules.any { it.id==preview.rules.single().id })
            }
            val shortcuts=ShortcutActions(real,repo)
            checkCase("deep_link_and_dynamic_shortcut") {
                check(shortcuts.resolve(Uri.parse(shortcuts.link(rule)))?.id==rule.id)
                check(runCatching { shortcuts.resolve(Uri.parse("hukori://run/${rule.id}?token=invalid")) }.isFailure)
                check(shortcuts.shell(rule).contains("am start"))
                dynamicId=rule.id;shortcuts.addDynamic(rule);check(shortcuts.isDynamic(rule.id))
                shortcuts.removeDynamic(rule.id);check(!shortcuts.isDynamic(rule.id));dynamicId=null
            }
            checkCase("execution_survives_recent_history_window") {
                repo.executions.run(rule).join()
                val id=checkNotNull(repo.executions.running.value[rule.id]?.executionId)
                fake.omitRecent=true
                fake.values[id]=fake.values.getValue(id).copy(status=RunStatus.SUCCESS)
                fake.listener?.onExecutionsChanged();repo.executions.refresh()
                check(rule.id !in repo.executions.running.value)
                check(repo.executions.records.value.any { it.id==id && it.status==RunStatus.SUCCESS })
            }
            checkCase("running_button_cancels_same_execution") {
                repo.executions.run(rule).join()
                val id=checkNotNull(repo.executions.running.value[rule.id]?.executionId)
                repo.executions.run(rule).join()
                check(fake.cancelled==id)
                check(rule.id !in repo.executions.running.value)
            }
            checkCase("disconnect_is_unknown_reconnect_reconciles") {
                repo.executions.run(rule).join()
                val id=checkNotNull(repo.executions.running.value[rule.id]?.executionId)
                repo.runtime.value=null;repo.executions.refresh()
                check(repo.executions.running.value[rule.id]?.unknown==true)
                fake.values[id]=fake.values.getValue(id).copy(status=RunStatus.FAILED,error="expected")
                repo.runtime.value=fake;repo.executions.refresh()
                check(rule.id !in repo.executions.running.value)
            }
            checkCase("old_protocol_fallback") {
                val old=FakeRuntime(legacy=true);repo.runtime.value=old
                repo.executions.run(rule).join()
                val id=checkNotNull(repo.executions.running.value[rule.id]?.executionId)
                old.values[id]=old.values.getValue(id).copy(status=RunStatus.SUCCESS)
                repo.executions.refresh();check(rule.id !in repo.executions.running.value)
            }
            runner.finish(Activity.RESULT_OK,Bundle().apply { putString("stream","HUKORI_LIBRARY passed=$passed failed=0") })
        } catch(e: Throwable) {
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply { putString("stream","HUKORI_LIBRARY passed=$passed failed=1");putString("stack",android.util.Log.getStackTraceString(e)) })
        } finally {
            observer.close(); repo.runtime.value=null
            dynamicId?.let { ShortcutActions(real,repo).removeDynamic(it) }
        }
    }
    private class FakeRuntime(val legacy: Boolean=false): IHukoriRuntime.Stub() {
        override fun gestureControl(request:String):String = error("Gesture recording is not provided by this fixture")
        override fun submitExternal(payload:String,receipt:com.hewei.hukori.ipc.IHukoriExternalReceipt) = error("External ingress is outside this fixture")
        override fun getActiveExternalOccurrences():String = error("External ingress is outside this fixture")
        override fun attachPanelHost(host: com.hewei.hukori.ipc.IHukoriPanelHost) {}
        override fun detachPanelHost(host: com.hewei.hukori.ipc.IHukoriPanelHost) {}
        override fun getSavedWifiNetworks() = "[]"
        override fun getNotificationHideRules() = "{\"rules\":[],\"ready\":true}"
        override fun restoreNotificationHideRules(hideId: String, all: Boolean) = "{\"status\":\"SUBMITTED\"}"

        override fun attachSystemBarHost(host:com.hewei.hukori.ipc.IHukoriSystemBarHost) {}
        override fun detachSystemBarHost(host:com.hewei.hukori.ipc.IHukoriSystemBarHost) {}
        override fun attachNotificationHost(host:com.hewei.hukori.ipc.IHukoriNotificationHost) {}
        override fun detachNotificationHost(host:com.hewei.hukori.ipc.IHukoriNotificationHost) {}
        override fun notificationAppReady() {}
        override fun notificationCallback(key:String,token:String,action:String,reply:String)="fixture"

        override fun attachDialogHost(host:com.hewei.hukori.ipc.IHukoriDialogHost) {}
        override fun detachDialogHost(host:com.hewei.hukori.ipc.IHukoriDialogHost) {}
        override fun startInputPick(request:String,callback:com.hewei.hukori.ipc.IHukoriPickResult):String=error("Picker is not provided by this fixture")
        override fun cancelInputPick(requestId:String){}
        override fun attachNetworkPeer(host:com.hewei.hukori.ipc.IHukoriNetworkHost) = Unit
        override fun detachNetworkPeer(host:com.hewei.hukori.ipc.IHukoriNetworkHost) = Unit
        override fun getNetworkPeer():com.hewei.hukori.ipc.IHukoriNetworkHost? = null
        override fun networkBackendChanged() = Unit
        override fun attachScreenshotHost(host:com.hewei.hukori.ipc.IHukoriScreenshotHost,application:Boolean) {}
        override fun detachScreenshotHost(host:com.hewei.hukori.ipc.IHukoriScreenshotHost,application:Boolean) {}
        override fun getScreenshotHostState(application:Boolean)=com.hewei.hukori.model.Wire.json.encodeToString(com.hewei.hukori.model.ScreenshotHostState())
        override fun selectScreenshotArea(configuration:String,callback:com.hewei.hukori.ipc.IHukoriScreenshotResult):String=error("fixture")
        override fun cancelScreenshotSelection(requestId:String) {}
        override fun openScreenshotArtifact(requestId:String):android.os.ParcelFileDescriptor=error("fixture")
        override fun getRuntimeWindowState(query:String)=com.hewei.hukori.model.Wire.json.encodeToString(com.hewei.hukori.model.RuntimeWindowState())
        override fun getDialogHostState() = "{}"
        override fun getDeviceCapabilityState() = Wire.json.encodeToString(DeviceCapabilityState())
        override fun getExecutionOutput(id: String, offset: Int) = Wire.json.encodeToString(ExecutionOutputPage())
        override fun registerLifecycleListener(listener:com.hewei.hukori.ipc.IHukoriRuntimeLifecycle){}
        override fun unregisterLifecycleListener(listener:com.hewei.hukori.ipc.IHukoriRuntimeLifecycle){}
        override fun detachInjectedShell(shell:com.hewei.hukori.ipc.IHukoriShell){}
        override fun registerHookListener(listener:com.hewei.hukori.ipc.IHukoriStoreListener) {}
        override fun unregisterHookListener(listener:com.hewei.hukori.ipc.IHukoriStoreListener) {}
        override fun connectHookPeer(lifetime:android.os.IBinder):com.hewei.hukori.ipc.IHukoriHookPeer=error("unused")
        override fun getHookPage(request:ByteArray)=ByteArray(0)
        override fun submitBatch(events:ByteArray) {}
        override fun executeStoredDraft(id:String):String=error("unused")
        val values=ConcurrentHashMap<String,ExecutionRecord>();var listener: IHukoriExecutionListener?=null
        var omitRecent=false;var cancelled=""
        override fun queryShortcuts(packageName:String,userId:Int,pinnedOnly:Boolean):String = "{\"items\":[]}"
        override fun startCapabilityCapture(request:String,callback:com.hewei.hukori.ipc.IHukoriPickResult):String = error("本替身不执行真实采集")
        override fun cancelCapabilityCapture(requestId:String) {}
        override fun getTileDefaultNetwork(userId:Int):android.net.Network? = null
        override fun getTileSensorBlocked(userId:Int,sensorId:Int):Boolean = false
        override fun getTileColorActivated(userId:Int,reduceBrightColors:Boolean):Boolean = false
        override fun getTileMobileData(userId:Int):IntArray = intArrayOf(-1,-1)
        override fun getTileActiveSubscription(userId:Int):Int = -1
        override fun openApplicationDirectory(observer: IHukoriDirectoryObserver): IHukoriApplicationDirectory =
            throw UnsupportedOperationException("This legacy runtime has no system application directory")
        override fun getProtocolVersion(): Int { if(legacy)error("legacy");return 2 }
        override fun getState()=Wire.json.encodeToString(RuntimeState(connected=true,running=values.values.filter { it.status==RunStatus.RUNNING }.map { it.id }))
        override fun getRecords()=Wire.json.encodeToString(if(omitRecent) emptyList() else values.values.toList())
        override fun updateRules(snapshot: String) {}
        override fun run(id: String)=error("unused")
        override fun cancel(id: String) { cancelled=id;values.computeIfPresent(id) { _,v -> v.copy(status=RunStatus.CANCELLED) };listener?.onExecutionsChanged() }
        override fun submit(event: String) {}
        override fun getSnapshot()=Wire.json.encodeToString(RuleSnapshot())
        override fun executeDraft(payload: String): String {
            val rule=Wire.json.decodeFromString<RuleDefinition>(payload)
            val record=ExecutionRecord(ruleId=rule.id,ruleName=rule.name,environment="owned fake Binder")
            values[record.id]=record;listener?.onExecutionsChanged();return record.id
        }
        override fun attachShell(shell: IHukoriShell) {}
        override fun systemUiHeartbeat() {}
        override fun attachInjectedShell(shell: IHukoriShell) {}
        override fun getExecutionRecords(ids: Array<out String>)=Wire.json.encodeToString(if(ids.isEmpty()) values.values.filter { it.status==RunStatus.RUNNING } else ids.mapNotNull { values[it] })
        override fun registerExecutionListener(value: IHukoriExecutionListener) { listener=value }
        override fun unregisterExecutionListener(value: IHukoriExecutionListener) { if(listener===value)listener=null }
    }
}
