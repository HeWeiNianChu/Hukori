package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class VariableScriptApiTest {
    private fun eval(host:LocalRuntimeHost,owner:String,source:String,language:Language=Language.JS,
        applicationData:RuntimeData?=null,extra:Map<String,Any?> = emptyMap()):Any? {
        val token=RunToken();val space=host.variables.command(RuleDefinition(id=owner))
        val api=HukoriScriptApi(token,{},variables=ScriptVariables(host.variables,space,host),compatibility=ShortXBridge(host){it.id},applicationData=applicationData)
        val bindings=mapOf("hukori" to api,"shortx" to api)+extra
        return try{VariableInvocation.enter(VariableInvocation.Frame(owner,0,token,language)){
            if(language==Language.JS)RhinoEngine().use{it.evaluate(source,bindings,token)}else MvelEngine().use{it.evaluate(source,bindings,token)}
        }}finally{api.detach()}
    }

    private class ApplicationSetData:RuntimeData {
        private var settings=ApplicationSetsSettings()
        override fun configuration()=RuleSnapshot()
        override fun rule(id:String):RuleDefinition?=null
        override fun query(command:Boolean,title:String,description:String?)=emptyList<String>()
        override fun setEnabled(id:String,enabled:Boolean) {}
        override fun updateVariables(change:(Map<String,VariableValue>)->Map<String,VariableValue>) {}
        override fun applicationSetSettings()=settings
        override fun mutateApplicationSets(change:(ApplicationSetsSettings)->ApplicationSetsSettings):ApplicationSetsSettings {
            settings=change(settings).validate();return settings
        }
        override fun installedApplications(checkActive:()->Unit)=listOf(
            InstalledApplication("a.one","One",false,userId=10),
            InstalledApplication("b.two","Two",true,userId=10,isXposedModule=true),
        )
    }

    @Test fun applicationSetApiWorksFromJavascriptAndMvel() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            val data=ApplicationSetData()
            val id=eval(host,"sets","hukori.createApplicationSetWithPackages('Work',['a.one','missing.pkg'])",applicationData=data).toString()
            assertEquals("true",eval(host,"sets","hukori.applicationSetExists('$id')",applicationData=data).toString())
            var scopeChecks=0
            val scoped=HukoriScriptApi(RunToken(),{},applicationData=data,checkScope={ scopeChecks++;check(scopeChecks<32) })
            assertTrue(scoped.applicationSetExists(id))
            assertTrue(scopeChecks>=3)
            scoped.detach()
            assertTrue(eval(host,"sets","hukori.renameApplicationSet('$id','Office')",Language.MVEL,data) as Boolean)
            assertEquals("Office",data.applicationSetSettings().find(id)!!.name)
            assertEquals("true",eval(host,"sets","hukori.applicationSetContains('$id','a.one')",Language.MVEL,data).toString())
            assertEquals("true",eval(host,"sets","hukori.applicationInstalled('b.two')",applicationData=data).toString())
            assertEquals(2,eval(host,"sets","hukori.getInstalledApplications().size()",Language.MVEL,data))
            assertEquals("5",eval(host,"sets","hukori.getApplicationSets().size()",applicationData=data))
            assertEquals(2,eval(host,"sets","hukori.getApplicationSetPackages('$id').size()",Language.MVEL,data))
            assertEquals("2",eval(host,"sets","hukori.getApplicationSetMembers('$id').size()",applicationData=data))
            assertEquals("false",eval(host,"sets","hukori.getApplicationSetMembers('$id').get(1).get('isInstalled')",Language.MVEL,data).toString())
            assertEquals("1",eval(host,"sets","hukori.getApplicationSetPackages('xposed').size()",applicationData=data))
            assertEquals(1,eval(host,"sets","hukori.addApplicationsToSet('$id', values)",Language.MVEL,data,
                mapOf("values" to listOf("b.two"))))
            assertEquals(listOf("a.one","missing.pkg","b.two"),data.applicationSetPackages(id))
            assertEquals("1",eval(host,"sets","hukori.removeApplicationsFromSet('$id',['a.one'])",applicationData=data))
            assertEquals(listOf("missing.pkg","b.two"),data.applicationSetPackages(id))
            eval(host,"sets","hukori.deleteApplicationSet('$id')",Language.MVEL,data)
            assertFalse(data.applicationSetExists(id))

            val detached=HukoriScriptApi(RunToken(),{},applicationData=data)
            detached.detach()
            assertThrows(IllegalStateException::class.java) { detached.getApplicationSets() }
        }
    }

    @Test fun approvedApplicationSetApiHasIdenticalDescriptionAndMutationContractsInBothLanguages() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            for (language in listOf(Language.JS, Language.MVEL)) {
                val data = ApplicationSetData()
                val id = eval(host,"sets","hukori.createApplicationSet('Work','Description / 描述')",language,data).toString()
                assertEquals("Description / 描述", data.applicationSetSettings().find(id)!!.description)
                assertEquals("true", eval(host,"sets","hukori.addApplicationToSet('$id','a.one')",language,data).toString())
                assertEquals("false", eval(host,"sets","hukori.addApplicationToSet('$id','a.one')",language,data).toString())
                assertEquals(if(language==Language.JS) "1" else 1, eval(host,"sets","hukori.applicationSetPackages('$id').size()",language,data))
                assertEquals(if(language==Language.JS) "5" else 5, eval(host,"sets","hukori.applicationSets().size()",language,data))
                val api = HukoriScriptApi(RunToken(),{},applicationData=data)
                val row = api.applicationSets().single { it["id"] == id }
                assertEquals(setOf("id","name","description","builtIn","memberCount"), row.keys)
                assertEquals(false, row["builtIn"]); assertEquals(1, row["memberCount"])
                api.detach()
                assertEquals("true", eval(host,"sets","hukori.removeApplicationFromSet('$id','a.one')",language,data).toString())
                assertEquals("false", eval(host,"sets","hukori.removeApplicationFromSet('$id','a.one')",language,data).toString())
                assertThrows(Exception::class.java) { eval(host,"sets","hukori.addApplicationToSet('all','a.one')",language,data) }
            }
        }
    }

    @Test fun applicationSetApiBoundsIterableAndStringPackageInputs() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            val data=ApplicationSetData()
            val id=eval(host,"sets","hukori.createApplicationSet('Work')",applicationData=data).toString()
            assertThrows(Exception::class.java) {
                eval(host,"sets","hukori.addApplicationsToSet('$id', values)",Language.MVEL,data,
                    mapOf("values" to listOf("a."+"x".repeat(ApplicationSetCapabilities.MAX_PACKAGE_NAME_LENGTH))))
            }
            assertThrows(Exception::class.java) {
                eval(host,"sets","hukori.addApplicationsToSet('$id',['${"a."+"x".repeat(ApplicationSetCapabilities.MAX_PACKAGE_NAME_LENGTH)}'])",
                    applicationData=data)
            }
            assertThrows(Exception::class.java) {
                eval(host,"sets","hukori.addApplicationsToSet('$id', values)",Language.MVEL,data,
                    mapOf("values" to List(ApplicationSetCapabilities.MAX_ACTION_PACKAGES) { "a."+"x".repeat(127) }))
            }
            assertThrows(Exception::class.java) {
                eval(host,"sets","hukori.addApplicationsToSet('$id', value)",applicationData=data,
                    extra=mapOf("value" to "a.one\n".repeat(ApplicationSetCapabilities.MAX_ACTION_PACKAGES+1)))
            }
            assertTrue(data.applicationSetPackages(id).isEmpty())
        }
    }
    @Test fun aliasesAndInt64RemainExact() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            assertEquals("true",eval(host,"a","hukori === shortx"))
            eval(host,"a","hukori.createGlobalVar('大数','Int',9007199254740993n);")
            assertEquals("9007199254740994",eval(host,"a","hukori.getGlobalVar('大数') + 1n"))
            assertEquals(9007199254740993L,eval(host,"b","hukori.getGlobalVar('大数')",Language.MVEL))
            assertEquals("9007199254740993",eval(host,"b","shortx.readGlobalVar('大数')"))
            eval(host,"a","hukori.createGlobalVar('list','Int List',[9007199254740993n]);")
            assertEquals("9007199254740994",eval(host,"a","hukori.getGlobalVar('list').get(0) + 1n"))
            eval(host,"a","hukori.updateGlobalVar('list','AppendToLast',7n);")
            assertEquals(listOf(9007199254740993L,7L),host.variables.cell(host.variables.global,"list")!!.value)
        }
    }
    @Test fun javaAndJavascriptObjectsSurviveNewEngineAndCrossLanguageAccess() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            eval(host,"a","hukori.createCommandParam('java','Object',new java.util.HashMap()); hukori.getCommandParam('java').put('v',7);")
            eval(host,"a","hukori.createCommandParam('js','Object',({count:3,increase:function(){return ++this.count;}}));")
            assertEquals("4",eval(host,"a","hukori.getCommandParam('js').increase()"))
            assertEquals(5.0,eval(host,"a","hukori.callObjectMethod(hukori.getCommandParam('js'),'increase',[]) ",Language.MVEL))
            assertEquals("7",eval(host,"a","hukori.getCommandParam('java').get('v')"))
            assertEquals("false",eval(host,"b","hukori.hasCommandParam('js')"))
            eval(host,"a","hukori.deleteCommandParam('js');hukori.deleteCommandParam('java');")
        }
    }
    @Test fun exportedFacadeCannotReadAnotherCommandsPrivateParameters() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            eval(host,"a","hukori.createCommandParam('private','String','a'); hukori.createGlobalVar('oldApi','Object',hukori);")
            assertThrows(Exception::class.java){eval(host,"b","hukori.getGlobalVar('oldApi').getCommandParam('private')")}
            eval(host,"a","hukori.deleteGlobalVar('oldApi');")
        }
    }
    @Test fun retainedCleanupClosureRunsAfterOriginalTokenWasDetached() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            eval(host,"a","hukori.createGlobalVar('count','Int',0n);hukori.createCommandParam('managed','Object');hukori.setCommandObject('managed',{},function(o){hukori.updateGlobalVar('count','Plus1');});")
            eval(host,"a","hukori.deleteCommandParam('managed')")
            assertTrue(host.variables.awaitCleanup());assertEquals(1L,host.variables.cell(host.variables.global,"count")!!.value)
        }
    }
    @Test fun savedJsFunctionCalledFromMvelStillReadsExactBigInt() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            eval(host,"a","hukori.createGlobalVar('large','Int',9007199254740993n);hukori.createCommandParam('fn','Object',function(){return hukori.getGlobalVar('large')+1n;});")
            assertEquals(java.math.BigInteger("9007199254740994"),eval(host,"a","hukori.callFunction(hukori.getCommandParam('fn'),[])",Language.MVEL))
            eval(host,"a","hukori.deleteCommandParam('fn');")
        }
    }

    @Test fun allOrdinaryTypesReadWriteAndCompareFromJavascriptAndMvel() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            eval(host,"a","hukori.createGlobalVar('s','String','a');hukori.createGlobalVar('ss','String List',['a','b']);hukori.createGlobalVar('i','Int',7n);hukori.createGlobalVar('ii','Int List',[7n,8n]);hukori.createGlobalVar('b','Boolean',true);hukori.createGlobalVar('bb','Boolean List',[true,false]);")
            assertEquals("true",eval(host,"a","hukori.compareGlobalVar('ss','EqualTo',['a','b']) && hukori.compareGlobalVar('ii','Contains',[7n]) && hukori.compareGlobalVar('bb','EqualTo',[true,false])"))
            eval(host,"a","hukori.updateGlobalVar('s','Set','a'+'b');hukori.updateGlobalVar('ss','Set',['new']);hukori.updateGlobalVar('bb','Invert');")
            assertEquals("ab",eval(host,"b","hukori.getGlobalVar('s')",Language.MVEL))
            assertEquals(listOf("new"),eval(host,"b","hukori.getGlobalVar('ss')",Language.MVEL))
            assertEquals(listOf(false,true),eval(host,"b","hukori.getGlobalVar('bb')",Language.MVEL))
            eval(host,"b","hukori.setGlobalVar('ii',[10L,11L]);hukori.setGlobalVar('b',false)",Language.MVEL)
            assertEquals("11",eval(host,"a","hukori.getGlobalVar('ii').get(0)+1n"))
            assertEquals("false",eval(host,"a","hukori.getGlobalVar('b')"))
        }
    }

}
