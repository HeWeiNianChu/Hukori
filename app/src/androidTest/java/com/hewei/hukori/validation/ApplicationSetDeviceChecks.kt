package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.data.ApplicationSetMemberDraft
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Own-package Store, scripts and directory only. No system action, Hook or other app data is touched. */
object ApplicationSetDeviceChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(runner.targetContext.packageName == "com.hewei.hukori.applicationsetshewei.editorcheck")
        val app = runner.targetContext.applicationContext as HukoriApplication
        val repo = app.repository
        val directory = File(app.getExternalFilesDir(null), "application-sets-${System.currentTimeMillis()}").apply { mkdirs() }
        val results = JSONArray()
        val prefix = "hukori-check-${UUID.randomUUID()}"
        val originalIds = repo.applicationSets.value.sets.map { it.id }.toSet()
        val manager = "$prefix:manager"
        val setId = UUID.randomUUID().toString()
        val ownedSetIds = linkedSetOf(setId)
        fun record(name: String, body: () -> Unit) {
            val start = System.nanoTime(); body()
            results.put(JSONObject().put("case",name).put("status","passed").put("durationNanos",System.nanoTime()-start))
        }
        var failure: Throwable? = null
        var directoryFixture: ApplicationDirectoryFixture? = null
        var cleanupCompleted = true
        try {
            check(repo.publish()) { "Owned Store is unavailable" }
            directoryFixture = ApplicationDirectoryFixture.install(app, repo)
            record("member-confirm-parent-cancel") {
                runBlocking {
                    val parent = repo.openApplicationSetManagementDraft(manager)
                    repo.openApplicationSetMemberDraft(manager,setId,true)
                    repo.updateApplicationSetMemberDraft(manager,setId,ApplicationSetMemberDraft(workingName=prefix,
                        workingPackages=listOf("hukori.uninstalled.test"), workingDescription="描述 / description"))
                    repo.applyApplicationSetMemberDraft(manager,setId)
                    check(parent.value.working.find(setId)?.description == "描述 / description")
                    check(repo.applicationSets.value.find(setId) == null)
                    repo.discardApplicationSetManagementDraft(manager)
                    check(repo.applicationSets.value.find(setId) == null)
                }
            }
            record("stale-delayed-writers-cannot-revive-confirmed-or-cancelled-drafts") {
                runBlocking {
                    val parent=repo.openApplicationSetManagementDraft(manager)
                    repo.openApplicationSetMemberDraft(manager,setId,true)
                    repo.updateApplicationSetManagementDraft(manager,parent.value)
                    repo.updateApplicationSetMemberDraft(manager,setId,ApplicationSetMemberDraft(workingName=prefix,
                        workingPackages=listOf("hukori.uninstalled.test")))
                    val childKey=com.hewei.hukori.data.ApplicationSetDraftKeys.member(manager,setId)
                    // Capture an actual writer's queued versions, then resume it after the atomic transition.
                    val gate=repo.javaClass.getDeclaredField("draftGate").apply { isAccessible=true }.get(repo)
                    val versionsField=repo.javaClass.getDeclaredField("draftVersions").apply { isAccessible=true }
                    @Suppress("UNCHECKED_CAST")
                    val queued=synchronized(gate) {
                        val versions=versionsField.get(repo) as Map<String,Long>
                        mapOf(manager to versions.getValue(manager),childKey to versions.getValue(childKey))
                    }
                    val resumeWriter=repo.javaClass.getDeclaredMethod("persistDrafts",Map::class.java).apply { isAccessible=true }
                    repo.applyApplicationSetMemberDraft(manager,setId)
                    resumeWriter.invoke(repo,queued)
                    check(repo.client!!.entry("draft",childKey)==null)
                    check(repo.loadDraft(manager)?.contains(setId)==true)
                    check(repo.applicationSets.value.find(setId)==null)
                    repo.discardApplicationSetManagementDraft(manager)
                    resumeWriter.invoke(repo,queued)
                    repo.flushDrafts()
                    check(repo.client!!.entry("draft",manager)==null)
                    check(repo.client!!.entry("draft",childKey)==null)
                    check(repo.readDraft(manager)==null && repo.readDraft(childKey)==null)
                    check(repo.applicationSets.value.find(setId)==null)
                }
            }
            record("member-input-does-not-wait-for-durable-write-gate") {
                runBlocking {
                    repo.openApplicationSetManagementDraft(manager)
                    repo.openApplicationSetMemberDraft(manager,setId,true)
                    val gate=repo.javaClass.getDeclaredField("assetWrites").apply { isAccessible=true }.get(repo)
                    val acquired=java.util.concurrent.CountDownLatch(1)
                    val edited=java.util.concurrent.CountDownLatch(1)
                    val worker=java.util.concurrent.Executors.newSingleThreadExecutor()
                    val held=worker.submit<Boolean> {
                        synchronized(gate) {
                            acquired.countDown()
                            edited.await(3,java.util.concurrent.TimeUnit.SECONDS)
                        }
                    }
                    try {
                        check(acquired.await(3,java.util.concurrent.TimeUnit.SECONDS))
                        runner.runOnMainSync {
                            try { repo.updateApplicationSetMemberDraft(manager,setId,ApplicationSetMemberDraft(workingName=prefix)) }
                            finally { edited.countDown() }
                        }
                        check(held.get(3,java.util.concurrent.TimeUnit.SECONDS)) { "Input waited for the durable write gate" }
                    } finally {
                        edited.countDown();worker.shutdown()
                        check(worker.awaitTermination(3,java.util.concurrent.TimeUnit.SECONDS))
                        repo.discardApplicationSetManagementDraft(manager)
                    }
                }
            }
            record("parent-confirm-preserves-description-and-uninstalled-member") {
                runBlocking {
                    repo.openApplicationSetManagementDraft(manager)
                    repo.openApplicationSetMemberDraft(manager,setId,true)
                    repo.updateApplicationSetMemberDraft(manager,setId,ApplicationSetMemberDraft(workingName=prefix,
                        workingPackages=listOf("hukori.uninstalled.test"), workingDescription="描述 / description"))
                    repo.applyApplicationSetMemberDraft(manager,setId)
                    repo.saveApplicationSetManagementDraft(manager)
                    check(repo.applicationSets.value.find(setId)?.packages == listOf("hukori.uninstalled.test"))
                    check(repo.applicationSets.value.find(setId)?.description == "描述 / description")
                }
            }
            record("late-member-update-is-rejected") {
                check(runCatching { repo.updateApplicationSetMemberDraft(manager,setId,ApplicationSetMemberDraft(workingName="late")) }.isFailure)
                check(repo.applicationSets.value.find(setId)?.name == prefix)
            }
            val installed = runBlocking { repo.installedApplications() }.map { it.application }
            record("partial-registration-failure-retains-cleanup-owner") {
                var registrations=0
                var unregisters=0
                val owned=object:ContextWrapper(app) {
                    override fun unregisterReceiver(receiver:BroadcastReceiver) {
                        unregisters++
                        if(unregisters==1) error("owned unregister failure")
                        super.unregisterReceiver(receiver)
                    }
                }
                val catalog=AndroidApplicationCatalog(owned,android.os.Process.myUid()/100000,{it.packageName},register={receiver,filter ->
                    registrations++
                    if(registrations==2) error("owned registration failure")
                    if(android.os.Build.VERSION.SDK_INT>=33) owned.registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED)
                    else @Suppress("DEPRECATION") owned.registerReceiver(receiver,filter)
                    receiver.onReceive(owned,android.content.Intent(android.content.Intent.ACTION_PACKAGE_ADDED,
                        android.net.Uri.parse("package:${app.packageName}")))
                })
                try {
                    val problem=runCatching {catalog.snapshot()}.exceptionOrNull()
                    check(problem?.message=="owned registration failure")
                    check(problem.suppressed.single().message=="owned unregister failure")
                    check(unregisters==1)
                } finally {catalog.close()}
                check(unregisters==2)
            }
            record("current-user-installed-directory") {
                check(installed.any { it.packageName == app.packageName })
                check(installed.all { it.userId == android.os.Process.myUid()/100000 })
                check(installed.map { it.packageName }.distinct().size == installed.size)
                File(directory,"installed.json").writeText(JSONArray(installed.map { JSONObject().put("package",it.packageName).put("label",it.label).put("system",it.isSystem) }).toString(2))
            }
            record("installed-legacy-and-modern-module-formats") {
                AndroidApplicationCatalog(app,android.os.Process.myUid()/100000,{it.packageName}).use { catalog ->
                    val snapshot=catalog.snapshot(includeModules=true)
                    check(snapshot.ready && snapshot.modulesReady)
                    val modules=snapshot.entries.filter{it.application.isXposedModule}.map{it.application.packageName}.toSet()
                    // This isolated package carries the checked-in modern metadata and no legacy flag.
                    @Suppress("DEPRECATION") val own=app.packageManager.getApplicationInfo(app.packageName,android.content.pm.PackageManager.GET_META_DATA)
                    check(own.metaData?.getBoolean("xposedmodule",false)!=true)
                    java.util.zip.ZipFile(own.sourceDir).use {zip->check(zip.getEntry("META-INF/xposed/module.prop")!=null)}
                    check(app.packageName in modules)
                    val legacy=installed.filter { row ->
                        @Suppress("DEPRECATION") val info=app.packageManager.getApplicationInfo(row.packageName,android.content.pm.PackageManager.GET_META_DATA)
                        info.metaData?.getBoolean("xposedmodule",false)==true
                    }.map{it.packageName}
                    check(legacy.isNotEmpty()) {"No installed legacy module sample; legacy device classification remains unverified"}
                    check(modules.containsAll(legacy))
                    File(directory,"module-formats.json").writeText(JSONObject().put("modernOnly",app.packageName)
                        .put("legacy",JSONArray(legacy)).put("allModules",JSONArray(modules.toList())).toString(2))
                }
            }
            val data = object : RuntimeData {
                override fun configuration() = RuleSnapshot()
                override fun rule(id:String):RuleDefinition? = null
                override fun query(command:Boolean,title:String,description:String?) = emptyList<String>()
                override fun setEnabled(id:String,enabled:Boolean) = Unit
                override fun updateVariables(change:(Map<String,VariableValue>)->Map<String,VariableValue>) = Unit
                override fun applicationSetSettings() = repo.applicationSets.value
                override fun mutateApplicationSets(change:(ApplicationSetsSettings)->ApplicationSetsSettings) = repo.mutateApplicationSets(change)
                override fun installedApplications(checkActive:()->Unit):List<InstalledApplication> { checkActive(); return installed }
            }
            for (language in Language.entries.filter { it == Language.JS || it == Language.MVEL }) record("${language.name}-approved-api") {
                val token = RunToken()
                val api = HukoriScriptApi(token,{},applicationData=data)
                val source = "hukori.addApplicationToSet('$setId','hukori.test.member'); hukori.applicationSetContains('$setId','hukori.test.member')"
                try {
                    val result = if(language == Language.JS) RhinoEngine().use { it.evaluate(source,mapOf("hukori" to api),token) }
                        else MvelEngine().use { it.evaluate(source,mapOf("hukori" to api),token) }
                    check(result == if(language==Language.JS) "true" else true)
                    check(api.applicationSetPackages(setId).toSet() == setOf("hukori.uninstalled.test","hukori.test.member"))
                    check(api.applicationSets().single { it["id"] == setId }["description"] == "描述 / description")
                    fun execute(code:String):Any? = if(language==Language.JS) RhinoEngine().use {it.evaluate(code,mapOf("hukori" to api),token)}
                        else MvelEngine().use {it.evaluate(code,mapOf("hukori" to api),token)}
                    // Rhino's existing evaluation transport is text; MVEL returns native values.
                    fun expect(code:String,expected:Any) {
                        check(execute(code)==if(language==Language.JS)expected.toString() else expected) { code }
                    }
                    val scriptId=execute("hukori.createApplicationSet('$prefix-${language.name}','API description')").toString()
                    ownedSetIds+=scriptId
                    expect("hukori.applicationSetExists('$scriptId')",true)
                    expect("hukori.addApplicationToSet('$scriptId','hukori.api.member')",true)
                    expect("hukori.addApplicationToSet('$scriptId','hukori.api.member')",false)
                    expect("hukori.applicationSetContains('$scriptId','hukori.api.member')",true)
                    expect("hukori.applicationSetPackages('$scriptId').size()",1)
                    expect("hukori.applicationSets().size()",originalIds.size+6)
                    expect("hukori.renameApplicationSet('$scriptId','$prefix-renamed-${language.name}')",true)
                    val row=api.applicationSets().single{it["id"]==scriptId}
                    check(row.keys==setOf("id","name","description","builtIn","memberCount"))
                    check(row["description"]=="API description" && row["builtIn"]==false && row["memberCount"]==1)
                    expect("hukori.removeApplicationFromSet('$scriptId','hukori.api.member')",true)
                    expect("hukori.removeApplicationFromSet('$scriptId','hukori.api.member')",false)
                    expect("hukori.deleteApplicationSet('$scriptId')",true)
                    expect("hukori.applicationSetExists('$scriptId')",false)
                } finally { token.cancelled = true }
                check(runCatching { api.applicationSetPackages(setId) }.isFailure)
            }
            record("preset-readonly-and-idempotent-members") {
                val initial=repo.applicationSets.value
                check(runCatching { repo.mutateApplicationSets { ApplicationSetCapabilities.add(it,"all",listOf(app.packageName)) } }.isFailure)
                check(repo.applicationSets.value==initial)
                val after=repo.mutateApplicationSets { ApplicationSetCapabilities.add(it,setId,listOf("hukori.test.member")) }
                check(after==initial)
            }
            record("owned-native-package-targets-platform-effects-intercepted") {
                // Exercise the production parser/controller with this package's Store. The
                // final platform binding is deliberately intercepted; no system effect is claimed.
                LocalRuntimeHost(app,ShellExecutor("/system/bin/sh")).use { base ->
                    val ownData=data
                    val host=object:RuntimeHost by base {override val data:RuntimeData=ownData}
                    for(provider in ApplicationPackageTargets.providers) {
                        val received=java.util.concurrent.atomic.AtomicReference<List<String>>()
                        val controller=SystemControlController(SystemControlBackend { _,_ -> object:SystemControlBinding {
                            override fun execute(plan:SystemControlPlan,token:RunToken):Any {
                                token.check()
                                received.set(if(provider in ApplicationCapabilities.providers)ApplicationCapabilities.packages(plan) else ApplicationServices.packages(plan))
                                return true
                            }
                            override fun read(plan:SystemControlPlan,token:RunToken):Any=execute(plan,token)
                            override fun matches(plan:SystemControlPlan,value:Any)=value as Boolean
                        } },{android.os.Process.myUid()/100000})
                        val key=requireNotNull(ApplicationPackageTargets.packageKey(provider))
                        val target=ScriptNode(provider=provider,configuration=mapOf(key to JsonPrimitive(app.packageName),"applicationSetIds" to JsonPrimitive(setId)))
                        val completed=java.util.concurrent.LinkedBlockingQueue<ExecutionRecord>()
                        val engine=RuleEngine("owned-application-set-target",host=host,
                            changed={if(it.status!=RunStatus.RUNNING)completed.add(it)},
                            configureHandlers={handlers->SystemControlRuntime.register(handlers,host,controller)})
                        val rule=if(provider in SystemControls.conditions) RuleDefinition(hook=null,conditions=listOf(target))
                            else RuleDefinition(hook=null,actions=listOf(target))
                        engine.prepareRule(rule)
                        try {
                            fun execute() {
                                engine.run(rule)
                                val result=checkNotNull(completed.poll(10,java.util.concurrent.TimeUnit.SECONDS)) {"Owned target timed out: $provider"}
                                check(result.status==RunStatus.SUCCESS) {"$provider: ${result.status} ${result.error}"}
                            }
                            execute()
                            val expected=(listOf(app.packageName)+repo.applicationSets.value.find(setId)!!.packages).distinct()
                            check(received.get()==expected)
                            val member="hukori.target.${provider.replace('.', '_')}"
                            repo.mutateApplicationSets {ApplicationSetCapabilities.add(it,setId,listOf(member))}
                            execute();check(received.get()==expected+member)
                            repo.mutateApplicationSets {ApplicationSetCapabilities.remove(it,setId,setOf(member))}
                            results.put(JSONObject().put("provider",provider).put("union",true).put("latestMembers",true).put("systemEffect","intercepted / not executed"))
                        } finally {engine.close();check(engine.awaitClosed(3000));controller.close();check(controller.awaitClosed(3000))}
                    }
                }
            }
            record("deleted-reference-does-not-match") {
                val selection=ApplicationTargetSelection(setOf("explicit.app"),setOf(setId))
                check(ApplicationSetTargetIndex(0,repo.applicationSets.value).matches(selection,0,listOf("explicit.app")))
                repo.mutateApplicationSets { ApplicationSetCapabilities.delete(it,setId) }
                check(!ApplicationSetTargetIndex(0,repo.applicationSets.value).matches(selection,0,listOf("explicit.app")))
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            // Finish only after cleanup; Instrumentation.finish can terminate this process.
            runCatching {
                runBlocking { repo.discardApplicationSetManagementDraft(manager) }
                ownedSetIds.filterNot(originalIds::contains).forEach { id ->
                    if(repo.applicationSets.value.find(id)!=null)repo.mutateApplicationSets { ApplicationSetCapabilities.delete(it,id) }
                    check(repo.applicationSets.value.find(id)==null)
                }
            }.onFailure { cleanup ->
                cleanupCompleted = false
                if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup)
            }
        }
        runCatching { directoryFixture?.close() }.onFailure { cleanup ->
            cleanupCompleted = false
            if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup)
        }
        File(directory,"report.json").writeText(JSONObject().put("package",app.packageName)
            .put("directory", directoryFixture?.evidence() ?: JSONObject.NULL).put("cleanupCompleted", cleanupCompleted)
            .put("status",if (failure == null) "passed" else "failed").put("results",results).toString(2))
        failure?.let { File(directory,"failure.txt").writeText(it.stackTraceToString()) }
        runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply {
            putString("stream","HUKORI_APPLICATION_SETS ${if (failure == null) "passed" else "failed=${failure!!.message}"} dir=$directory\n")
        })
    }
}
