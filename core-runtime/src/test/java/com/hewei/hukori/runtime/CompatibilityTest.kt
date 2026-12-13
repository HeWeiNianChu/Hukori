package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class CompatibilityTest {
    @Test fun migrationPreservesLegacyPrivilegeAndDeadline() {
        val raw = """{"schemaVersion":1,"rules":[{"id":"old","name":"旧指令","hook":null,"actions":[{"id":"n","language":"SHELL","source":"id","root":false,"timeoutMs":5000}]}]}"""
        val next = Wire.decodeSnapshot(raw)
        assertEquals(2,next.schemaVersion); val node=next.rules.single().actions.single()
        assertEquals(ShellChannel.LEGACY_PROCESS,node.shellChannel);assertFalse(node.root);assertTrue(node.singleShot);assertEquals(5000,node.timeoutMs)
    }
    @Test fun compatibilityDefaultsDoNotAddDeadline() {
        assertEquals(0L,ScriptNode().timeoutMs)
        assertEquals(ShellChannel.APP_PROXY,ScriptNode().shellChannel)
        assertFalse(ScriptNode().singleShot)
        assertEquals("su --mount-master",RuntimePreferences().customSu)
    }
    @Test fun v2RoundtripPreservesMetadataAndTypedVariables() {
        val rule=RuleDefinition(description="说明",color="teal",icon="clock",group="系统",pinned=true,locals=mapOf("names" to VariableValue(items=listOf("a","b"))),parameters=mapOf("arg" to "x"))
        val snapshot=RuleSnapshot(rules=listOf(rule),globals=mapOf("count" to VariableValue("3")))
        assertEquals(snapshot,Wire.decodeSnapshot(Wire.json.encodeToString(snapshot)))
    }
    @Test fun shellSharedSessionRetainsCwdAndExports() {
        ShellSessions().use { s ->
            val token=RunToken().apply { deadlineNanos=System.nanoTime()+TimeUnit.SECONDS.toNanos(5) }
            assertEquals(0,s.execute("export HUKORI_TEST_VALUE=kept; cd /tmp","/bin/sh",false,token).code)
            assertEquals("kept:/tmp",s.execute("printf '%s:%s' \"\$HUKORI_TEST_VALUE\" \"\$PWD\"","/bin/sh",false,token).out)
            assertEquals("missing",s.execute("printf '%s' \"\${HUKORI_TEST_VALUE:-missing}\"","/bin/sh",true,token).out)
        }
    }
    @Test fun shellExitAndStreamsStayAccurate() {
        ShellSessions().use { s ->
            val token=RunToken().apply { deadlineNanos=System.nanoTime()+TimeUnit.SECONDS.toNanos(5) }
            val r=s.execute("printf out; printf err >&2; false","/bin/sh",false,token)
            assertEquals(1,r.code);assertEquals("out",r.out);assertEquals("err",r.err)
            assertEquals(7,s.execute("exit 7","/bin/sh",true,token).code)
        }
    }
    @Test fun quotedSuArgumentsAreNotShellInterpolated() {
        assertEquals(listOf("/bin/sh","-c","printf '%s' literal"),ShellSessions.parseArgv("/bin/sh -c \"printf '%s' literal\""))
        assertEquals(listOf("su","--mount-master"),ShellSessions.parseArgv("su --mount-master"))
        try {ShellSessions.parseArgv("su '");fail()}catch(_:IllegalArgumentException){}
    }
    @Test fun bridgeQueryAndVariableOperationsMatchPublicContract() {
        val host=LocalRuntimeHost(null,ShellExecutor("/bin/sh"));val one=Samples.command().copy(name="alpha one",description="test",id="one")
        host.update { it.copy(rules=listOf(one),globals=mapOf("list" to VariableValue(items=listOf("a","a","b")))) }
        var executed="";val bridge=ShortXBridge(host) { executed=it.id;it.id }
        assertEquals(listOf("one"),bridge.queryDAIdByTitle("alpha"));assertEquals(emptyList<String>(),bridge.queryRuleIdByTitle("alpha"))
        bridge.writeGlobalVar("value","2");bridge.writeGlobalVarWithOp("value","",10);assertEquals("3",bridge.readGlobalVar("value"))
        bridge.writeGlobalVarWithOp("list","a",4);assertEquals(listOf("a","b"),bridge.readGlobalVar("list"))
        bridge.executeDAById("one");assertEquals("one",executed)
        host.close()
    }
    @Test fun injectedVariablesAndBridgeReachJavaScript() {
        val host=LocalRuntimeHost(null,ShellExecutor("/bin/sh"));host.update { it.copy(globals=mapOf("counter" to VariableValue("4"))) }
        val done=CountDownLatch(1);var record:ExecutionRecord?=null
        RuleEngine("test",host=host,changed={if(it.status!=RunStatus.RUNNING){record=it;done.countDown()}}).use { engine ->
            engine.run(RuleDefinition(hook=null,locals=mapOf("local" to VariableValue("x")),parameters=mapOf("name" to "y"),actions=listOf(ScriptNode(source="globalVarOf\$counter + localVarOf\$local + argOf\$name + shortx.readGlobalVar('counter')"))))
            assertTrue(done.await(5,TimeUnit.SECONDS));assertEquals(RunStatus.SUCCESS,record!!.status);assertEquals("4xy4",record!!.steps.single().output["jsRet"])
        }
        host.close()
    }
    @Test fun shellPreservesNewlinesAndForeignMarkers() {
        ShellSessions().use { shell ->
            val token=RunToken().apply { deadlineNanos=System.nanoTime()+TimeUnit.SECONDS.toNanos(5) }
            assertEquals("a\n",shell.execute("printf 'a\\n'","/bin/sh",false,token).out)
            assertEquals("a\n\n",shell.execute("printf 'a\\n\\n'","/bin/sh",false,token).out)
            assertEquals("HUKORI_foreign_OUT:7",shell.execute("printf HUKORI_foreign_OUT:7","/bin/sh",false,token).out)
        }
    }
    @Test fun variableTypesAndMissingStateArePreserved() {
        val host=LocalRuntimeHost(null,ShellExecutor("/bin/sh"));val bridge=ShortXBridge(host) { it.id }
        host.update { it.copy(globals=mapOf("number" to VariableValue("2",type=VariableType.INT64), "text" to VariableValue("true"))) }
        bridge.writeGlobalVarWithOp("number"," 3 ",13); assertEquals("5",bridge.readGlobalVar("number"))
        bridge.writeGlobalVarWithOp("text","",12); assertEquals("true",bridge.readGlobalVar("text"))
        bridge.writeGlobalVarWithOp("number","",7); assertEquals("NO VALUE",bridge.readGlobalVar("number"))
        try { bridge.writeGlobalVarWithOp("missing","",10);fail() } catch(_:NumberFormatException){}
        host.close()
    }

    @Test fun placeholdersKeepShortXQuotedAndIndexSemantics() {
        val bindings=mapOf("message" to "hello", "values" to listOf("a","b"), "missing" to null)
        assertEquals("\"hello\" + \"[a, b]\"[1]",ContextTemplates.inflate("{message} + {values}[1]",bindings,true))
        assertEquals("b",ContextTemplates.inflate("{values}[1]",bindings,false))
        assertEquals("a, b[8]",ContextTemplates.inflate("{values}[8]",bindings,false))
        assertEquals("hello",ContextTemplates.inflate("{message}",bindings,false))
        assertEquals("{unknown}",ContextTemplates.inflate("{unknown}",bindings,true))
        assertEquals("",ContextTemplates.inflate("{missing}",bindings,true))
    }
    @Test fun consolePublicMethodsAreAvailable() {
        val logs=mutableListOf<String>(); val console=HukoriConsole { logs.add(it) }
        console.info("info");console.warn("warn");console.error("error");console.group("group");console.log("nested");console.groupEnd()
        console.count("n");console.count("n");console.countReset("n");console.time("t");console.timeEnd("t")
        assertTrue(logs.contains("  nested"));assertTrue(logs.contains("COUNT [n]: 2"));assertTrue(logs.any { it.startsWith("TIMER [t]: ") })
    }

}
