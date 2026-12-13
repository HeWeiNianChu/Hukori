package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.hook.SystemVariables
import com.hewei.hukori.store.UserStores
import com.hewei.hukori.sql.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** App-UID-only fixtures. No system hooks, input injection, framework reload or user database access. */
object ActionConditionAuditChecks {
    const val PACKAGE="com.hewei.hukori.actionaudit.editorcheck"
    @JvmStatic fun startup(runner:Instrumentation) {
        check(runner.targetContext.packageName==PACKAGE)
        Thread.setDefaultUncaughtExceptionHandler { _,error ->
            runCatching { File(runner.targetContext.cacheDir,"audit-uncaught.txt").writeText(android.util.Log.getStackTraceString(error)) }
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply { putString("stream","HUKORI_ACTION_AUDIT UNCAUGHT\n${android.util.Log.getStackTraceString(error)}") })
        }
    }
    @JvmStatic fun run(runner:Instrumentation) {
        check(runner.targetContext.packageName==PACKAGE)
        val context=runner.targetContext
        val directory=File(context.getExternalFilesDir(null),"action-audit-${System.currentTimeMillis()}").apply { mkdirs() }
        val data=File(context.cacheDir,"action-audit-${UUID.randomUUID()}").apply { mkdirs() }
        val passed=JSONArray()
        val report=JSONObject().put("model",android.os.Build.MODEL).put("sdk",android.os.Build.VERSION.SDK_INT)
            .put("scope","owned app UID; screen/touch/dialog/toast ports are synthetic")
        fun test(name:String,body:()->Unit) {
            body();passed.put(name)
            runner.sendStatus(0,Bundle().apply { putString("test",name);putString("result","PASS") })
        }
        val fdsBefore=File("/proc/self/fd").list()?.size
        try {
            test("js_mvel_conversion_isolation_and_saved_handles") {
                RhinoEngine().use { js ->
                    check(js.evaluate("Object.prototype.ownedValue=9; 'true'",emptyMap(),RunToken())=="true")
                    check(js.evaluate("String(Object.prototype.ownedValue)",emptyMap(),RunToken())=="undefined")
                    js.prepare("counter.add(1); null").use { script ->
                        val counter=java.util.ArrayList<Any>()
                        repeat(100) { script.execute(mapOf("counter" to counter),RunToken()) }
                        check(counter.size==100)
                    }
                }
                MvelEngine().use { mvel ->
                    mvel.prepare("value + 1").use { script ->
                        check(script.execute(mapOf("value" to 41),RunToken())==42)
                        check(script.execute(mapOf("value" to "x"),RunToken())=="x1")
                    }
                }
            }
            test("shell_streams_exit_shared_environment_and_single_shot") {
                val direct=ShellExecutor().execute("printf out; printf err >&2; exit 7",false,RunToken())
                check(direct.code==7 && direct.out=="out" && direct.err=="err")
                ShellSessions().use { shell ->
                    check(shell.execute("export HUKORI_AUDIT_VALUE=kept; false","/system/bin/sh",false,RunToken()).code==1)
                    check(shell.execute("printf '%s' \"\$HUKORI_AUDIT_VALUE\"","/system/bin/sh",false,RunToken()).out=="kept")
                    check(shell.execute("printf '%s' \"\${HUKORI_AUDIT_VALUE:-fresh}\"","/system/bin/sh",true,RunToken()).out=="fresh")
                }
            }
            test("cancellation_wait_retains_running_query_owner") {
                val entered=CountDownLatch(1);val release=CountDownLatch(1);val retired=CountDownLatch(1)
                val query=OwnedDeviceQuery({ entered.countDown();check(release.await(3,TimeUnit.SECONDS));42 }) { retired.countDown() }
                val worker=Executors.newFixedThreadPool(2);val token=RunToken()
                try {
                    worker.execute(query);check(entered.await(2,TimeUnit.SECONDS))
                    val caller=worker.submit<Boolean> { try { token.awaitCompletion(query.future);false } catch(_:CancellationException) { true } }
                    token.cancelled=true;check(caller.get(1,TimeUnit.SECONDS));check(!query.cancelQueued() && retired.count==1L)
                    release.countDown();check(retired.await(2,TimeUnit.SECONDS));check(query.future.get()==42)
                } finally { release.countDown();worker.shutdownNow() }
            }
            test("screen_cached_reads_and_other_displays_progress_during_apply") {
                val entered=CountDownLatch(1);val release=CountDownLatch(1)
                val displays=listOf(DeviceDisplay("1","main",0,1,true,true),DeviceDisplay("2","external",1,2,false,false,1))
                val port=object:ScreenPowerPort {
                    override fun displays()=displays
                    override fun apply(display:DeviceDisplay,enabled:Boolean,connected:Boolean):Map<String,String> {
                        if(display.id=="1" && enabled) { entered.countDown();check(release.await(3,TimeUnit.SECONDS)) }
                        return emptyMap()
                    }
                    override fun close() { }
                }
                val manager=ScreenControlManager(port);val workers=Executors.newFixedThreadPool(2)
                try {
                    val slow=workers.submit { manager.control(DisplaySelection(),ScreenOperation.ENABLE) }
                    check(entered.await(2,TimeUnit.SECONDS))
                    workers.submit {
                        val external=DisplaySelection(DisplayScope.EXTERNAL)
                        check(manager.matches(external,ScreenRunState.OFF,ScreenMatchMode.ALL))
                        manager.control(external,ScreenOperation.ENABLE)
                        check(manager.matches(external,ScreenRunState.ON,ScreenMatchMode.ALL))
                    }.get(1,TimeUnit.SECONDS)
                    release.countDown();slow.get(2,TimeUnit.SECONDS)
                    val durations=LongArray(1000) {
                        val start=System.nanoTime();check(manager.matches(DisplaySelection(),ScreenRunState.ON,ScreenMatchMode.ALL));System.nanoTime()-start
                    }.sorted()
                    report.put("cachedScreenConditionNs",JSONObject().put("n",1000).put("p50",durations[499]).put("p95",durations[949]).put("p99",durations[989]))
                } finally { release.countDown();workers.shutdownNow();manager.close() }
            }
            test("five_dialog_kinds_close_late_handles_once") {
                for(kind in DialogKind.entries) {
                    val closed=AtomicInteger();val replies=AtomicInteger()
                    DialogQueue({_,_,done -> done(Result.success(DialogReply("back")));AutoCloseable { closed.incrementAndGet() } }).use { queue ->
                        val request=queue.submit(DialogSpec(kind=kind)) { replies.incrementAndGet() }
                        request.close();request.close();check(queue.size()==0)
                    }
                    check(closed.get()==1 && replies.get()==1)
                }
            }
            test("variables_dictionaries_scopes_and_real_store_reopen") {
                UserStores(File(data,"variables")).use { stores ->
                    SystemVariables(stores) { _,_-> }.use { variables ->
                        val registry=variables.registry(0)
                        val first=registry.command(RuleDefinition(id="audit-first",hook=null))
                        val second=registry.command(RuleDefinition(id="audit-second",hook=null))
                        registry.create(first,"private",VariableKind.STRING,"first")
                        check(registry.cell(second,"private")==null)
                        registry.create(registry.global,"exact",VariableKind.INT,Long.MAX_VALUE)
                        registry.create(registry.global,"dictionary",VariableKind.DICTIONARY,mapOf("long" to Long.MIN_VALUE,"list" to listOf(true,null,"text")))
                        registry.flush();check(registry.info(registry.global,"exact")!!.saved)
                        check(variables.registry(10).cell(variables.registry(10).global,"exact")==null)
                    }
                    SystemVariables(stores) { _,_-> }.use { variables ->
                        val registry=variables.registry(0)
                        check(registry.cell(registry.global,"exact")!!.value==Long.MAX_VALUE)
                        check(registry.cell(registry.global,"dictionary")!!.definition.type==VariableType.DICTIONARY)
                    }
                }
            }
            test("sql_all17_operations_types_transactions_and_resource_close") {
                val cancellation=object:SqlCancellation {
                    override fun check() { }
                    override fun deadlineNanos()=System.nanoTime()+TimeUnit.SECONDS.toNanos(30)
                    override fun onCancel(callback:Runnable)=AutoCloseable { }
                }
                SqlApi(context,android.os.Process.myUid()/100000,PACKAGE,"/system/bin/sh",cancellation,Runnable { },java.util.function.Function { it }).use { api ->
                    val plain=mapOf("profile" to "plain","access" to "readWrite","create" to true)
                    val database=File(data,"sql.db").path
                    api.open(database,plain).use { db ->
                        db.execute("CREATE TABLE fixture(id INTEGER PRIMARY KEY,value TEXT,b BLOB)")
                        db.execute("INSERT INTO fixture VALUES(?,?,?)",listOf(Long.MAX_VALUE,"text",byteArrayOf(1,2,3)))
                        val row=db.query("SELECT id,value,b FROM fixture")
                        check(row.get(0,0)==Long.MAX_VALUE);check((row.get(0,2) as ByteArray).contentEquals(byteArrayOf(1,2,3)))
                        check(db.scalar("SELECT count(*) FROM fixture",null)==1L)
                        db.batch("INSERT INTO fixture(id,value) VALUES(?,?)",listOf(listOf(1,"a"),listOf(2,"b")))
                        db.script("CREATE INDEX fixture_value ON fixture(value); CREATE TABLE imported(id INTEGER,value TEXT,b BLOB);")
                        db.validate("SELECT * FROM fixture");check(db.explain("SELECT * FROM fixture WHERE id=?",listOf(1)).size()>0)
                        check(db.schema().size()>0 && db.columns("fixture").size()==3 && db.indexes("fixture").size()>0)
                        check(db.check().get(0,0)=="ok")
                        db.begin();db.execute("DELETE FROM fixture");db.rollback();check(db.scalar("SELECT count(*) FROM fixture",null)==3L)
                        val export=File(data,"fixture.jsonl").path
                        check(db.export("SELECT * FROM fixture",null,export,"jsonl")==3L)
                        check(db.importFile(export,"jsonl","imported")==3L)
                        db.backup(File(data,"backup.db").path,mapOf("profile" to "plain"))
                        db.convert(File(data,"encrypted.db").path,mapOf("profile" to "sqlcipher4","key" to "audit-key"))
                    }
                    api.open(File(data,"encrypted.db").path,mapOf("profile" to "sqlcipher4","key" to "audit-key","access" to "readWrite")).use { db ->
                        db.check(true);db.rekey("audit-new-key")
                    }
                    api.open(File(data,"encrypted.db").path,mapOf("profile" to "sqlcipher4","key" to "audit-new-key")).use { db ->
                        check(db.scalar("SELECT count(*) FROM fixture",null)==3L)
                    }
                }
            }
            test("node_confirm_only_updates_parent_draft_and_discard_revokes_child") {
                val repo=(context.applicationContext as HukoriApplication).repository
                val original=ScriptNode(language=Language.JS,source="'old'")
                val parent=repo.edits.open("audit-${UUID.randomUUID()}",RuleDefinition(hook=null,actions=listOf(original)),false)
                val fragment=NodeFragment(CapabilityKind.ACTION,node=original)
                runBlocking {
                    val cancelled=repo.edits.beginNode(parent.key,fragment)
                    cancelled.update(fragment.copy(node=original.copy(source="'discard'")));cancelled.discard()
                    check(parent.working.value.actions.single()==original)
                    check(runCatching { cancelled.update(fragment) }.isFailure)
                    val confirmed=repo.edits.beginNode(parent.key,fragment)
                    confirmed.update(fragment.copy(node=original.copy(source="'confirmed'")));confirmed.confirm()
                    check(parent.working.value.actions.single().source=="'confirmed'")
                    parent.discard()
                }
            }
            report.put("passed",passed).put("status","PASS").put("fdsBefore",fdsBefore).put("fdsAfter",File("/proc/self/fd").list()?.size)
            File(directory,"report.json").writeText(report.toString(2))
            runner.finish(Activity.RESULT_OK,Bundle().apply { putString("stream","HUKORI_ACTION_AUDIT PASS ${passed.length()}\n$directory") })
        } catch(t:Throwable) {
            report.put("passed",passed).put("status","FAIL").put("error",android.util.Log.getStackTraceString(t))
            File(directory,"report.json").writeText(report.toString(2))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply { putString("stream","HUKORI_ACTION_AUDIT FAIL\n${android.util.Log.getStackTraceString(t)}\n$directory") })
        }
    }
}
