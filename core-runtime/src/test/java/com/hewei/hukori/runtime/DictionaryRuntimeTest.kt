package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class DictionaryRuntimeTest {
    private class Resource(val closed:AtomicInteger):AutoCloseable {override fun close(){closed.incrementAndGet()}}
    private fun eval(host:LocalRuntimeHost,owner:String,source:String,language:Language=Language.JS):Any? {
        val token=RunToken();val space=host.variables.command(RuleDefinition(id=owner))
        val api=HukoriScriptApi(token,{},variables=ScriptVariables(host.variables,space,host),compatibility=ShortXBridge(host){it.id})
        return try {VariableInvocation.enter(VariableInvocation.Frame(owner,0,token,language)){
            val bindings=mapOf("hukori" to api,"shortx" to api)
            if(language==Language.JS)RhinoEngine().use{it.evaluate(source,bindings,token)}else MvelEngine().use{it.evaluate(source,bindings,token)}
        }}finally{api.detach()}
    }
    @Test fun scriptsReadMixedNestedSnapshotsExactlyAcrossExecutions() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            eval(host,"a","hukori.createGlobalVar('d','Dictionary',{large:9007199254740993n,mixed:['x',true,null,{n:2n}]});")
            assertEquals("9007199254740994",eval(host,"b","hukori.getGlobalDictionaryValue('d','large') + 1n"))
            assertEquals("3",eval(host,"a","hukori.getGlobalDictionary('d').get('mixed').get(3).get('n') + 1n"))
            assertEquals(9007199254740993L,eval(host,"b","hukori.getGlobalDictionaryValue('d','large')",Language.MVEL))
            assertEquals("9007199254740994",eval(host,"a","shortx.readGlobalVar('d').get('large')+1n"))
            assertEquals("true",eval(host,"a","hukori === shortx && hukori.compareGlobalDictionaryValue('d','large','GreaterThan',1n)"))
            assertThrows(Exception::class.java){eval(host,"a","hukori.getGlobalDictionary('d').put('large',0n)")}
            eval(host,"a","hukori.setGlobalDictionaryValue('d','null',null);hukori.setGlobalDictionaryValue('d','large',4n)")
            assertEquals("true",eval(host,"a","hukori.hasGlobalDictionaryKey('d','null') && hukori.isGlobalDictionaryValueSet('d','null') && !hukori.hasGlobalDictionaryKey('d','missing')"))
            assertEquals("4",eval(host,"a","hukori.getGlobalDictionaryValue('d','large')"))
        }
    }
    @Test fun objectFunctionsAndCleanupSurviveScriptExitAndCommandDeletion() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            eval(host,"a","hukori.createCommandParam('d','Dictionary',{});hukori.createGlobalVar('closed','Int',0n);hukori.setCommandDictionaryObject('d','js',{n:1,next:function(){return ++this.n;}},function(o){hukori.updateGlobalVar('closed','Plus1');});")
            assertEquals("2",eval(host,"a","hukori.getCommandDictionaryValue('d','js').next()"))
            assertEquals(3.0,(eval(host,"a","hukori.callObjectMethod(hukori.getCommandDictionaryValue('d','js'),'next',[])",Language.MVEL) as Number).toDouble(),0.0)
            assertEquals("false",eval(host,"b","hukori.hasCommandParam('d')"))
            host.variables.retireCommand("a");assertTrue(host.variables.awaitCleanup());assertEquals(1L,host.variables.cell(host.variables.global,"closed")!!.value)
        }
    }
    @Test fun nestedObjectsShareIdentityWithOrdinaryObjectSlots() {
        val closed=AtomicInteger();val obj=Resource(closed);val r=VariableRegistry()
        r.create(r.global,"obj",VariableKind.OBJECT,obj)
        r.create(r.global,"d",VariableKind.DICTIONARY,mapOf("a" to listOf(obj,obj),"b" to mapOf("obj" to obj)))
        assertEquals(1,r.objectCount());assertEquals(4,r.info(r.global,"obj")!!.references)
        r.setDictionaryEntry(r.global,"d","a",DictionaryValues.encode(listOf(obj,obj)))
        assertEquals(4,r.info(r.global,"obj")!!.references)
        r.removeDictionaryEntry(r.global,"d","a");r.delete(r.global,"obj");assertEquals(0,closed.get())
        r.clear(r.global,"d");assertTrue(r.awaitCleanup());assertEquals(1,closed.get());assertEquals(0,r.objectCount());r.close()
    }
    @Test fun independentEntryWritesAreAtomicAndConflictRevisionsAreRejected() {
        val r=VariableRegistry();r.create(r.global,"d",VariableKind.DICTIONARY,emptyMap<String,Any>())
        val revision=r.dictionary(r.global,"d").revision
        val pool=Executors.newFixedThreadPool(4)
        try{(0 until 1000).map{i->pool.submit{r.setDictionaryEntry(r.global,"d","k$i",DictionaryValues.encode(i))}}.forEach{it.get()}}finally{pool.shutdown()}
        assertEquals(1000,r.dictionary(r.global,"d").definition.dictionary!!.entries.size)
        assertThrows(IllegalStateException::class.java){r.setDictionaryEntry(r.global,"d","bad",DictionaryValues.encode(1),revision)}
        assertNull(r.dictionaryEntry(r.global,"d","bad"));r.close()
    }
    @Test fun persistenceReloadKeepsKeysButNotLiveObjectsAndOldSnapshotStaysReadOnly() {
        val saved=mutableMapOf<String,VariableValue>()
        val persistence=object:VariablePersistence {
            override fun load(owner:String)=saved.toMap()
            override fun save(changes:List<VariableChange>){changes.forEach{if(it.value==null)saved.remove(it.name)else saved[it.name]=it.value!!}}
        }
        val r=VariableRegistry(persistence);val obj=Any()
        r.create(r.global,"d",VariableKind.DICTIONARY,mapOf("instance" to obj,"n" to 7L))
        val snapshot=r.dictionary(r.global,"d").value as Map<*,*>
        r.setDictionaryEntry(r.global,"d","n",DictionaryValues.encode(8L));r.flush()
        assertEquals(7L,snapshot["n"])
        val restored=VariableRegistry(persistence);assertEquals(8L,DictionaryValues.decode(restored.dictionaryEntry(restored.global,"d","n")!!))
        val entry=restored.dictionaryEntry(restored.global,"d","instance")!!;assertFalse(entry.isSet);assertNull(entry.instance)
        r.clear(r.global,"d");r.close();restored.close()
    }
    @Test fun savedFacadeAndCyclicInputCannotBypassScopeOrValidation() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            eval(host,"a","hukori.createCommandParam('d','Dictionary',{v:1});hukori.createGlobalVar('api','Object',hukori);")
            assertThrows(Exception::class.java){eval(host,"b","hukori.getGlobalVar('api').getCommandDictionaryValue('d','v')")}
            assertThrows(Exception::class.java){eval(host,"a","var cycle={};cycle.self=cycle;hukori.setCommandDictionary('d',cycle)")}
            assertEquals("1",eval(host,"a","hukori.getCommandDictionaryValue('d','v')"))
            eval(host,"a","hukori.deleteGlobalVar('api')")
        }
    }
    @Test fun remoteObjectStatusIsReadableButInstanceReadIsRejected() {
        val api=RemoteVariablesApi("a","hook",{0}){bytes->
            val q=Wire.json.decodeFromString<VariableRequest>(bytes.toString(Charsets.UTF_8))
            Wire.json.encodeToString(VariableReply(entry=DictionaryValue(DictionaryKind.OBJECT,isSet=true,objectClass="Sample"),result=true)).toByteArray()
        }
        VariableInvocation.enter(VariableInvocation.Frame("a",0,RunToken(),Language.JS)) {
            assertTrue(api.hasGlobalDictionaryKey("d","obj"));assertTrue(api.isGlobalDictionaryValueSet("d","obj"))
            assertThrows(IllegalArgumentException::class.java){api.getGlobalDictionaryValue("d","obj")}
            assertThrows(IllegalArgumentException::class.java){api.setGlobalDictionaryValue("d","obj",Any())}
        }
    }    @Test fun explicitObjectMarkerAndConstructedInstancesRemainObjectsInsideMixedLists() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            eval(host,"a","hukori.createGlobalVar('objects','Dictionary',{});var ref={n:3,next:function(){return ++this.n;}};function Item(){this.n=5;}hukori.setGlobalDictionaryValue('objects','mixed',[hukori.asDictionaryObject(ref),new Item()]);")
            assertEquals("4",eval(host,"a","hukori.getGlobalDictionaryValue('objects','mixed').get(0).next()"))
            assertEquals(2,host.variables.objectCount())
            eval(host,"a","hukori.clearGlobalDictionary('objects')");assertEquals(0,host.variables.objectCount())
        }
    }
    @Test fun oldPeerRejectsDictionaryBeforeSending() {
        var calls=0
        val api=RemoteVariablesApi("a","h",{0},protocol={15}){calls++;error("unexpected")}
        VariableInvocation.enter(VariableInvocation.Frame("a",0,RunToken(),Language.MVEL)) {
            assertThrows(IllegalStateException::class.java){api.setGlobalDictionaryValue("d","k",1L)}
            assertEquals(0,calls)
        }
    }

    @Test fun wholeUpdateRejectsTransportObjectClaimsWithoutRealInstance() {
        VariableRegistry().use { r ->
            r.create(r.global,"d",VariableKind.DICTIONARY,emptyMap<String,Any?>())
            val fake=DictionaryValue(DictionaryKind.DICTIONARY,entries=mapOf("object" to DictionaryValue(DictionaryKind.OBJECT,objectClass="Sample")))
            assertThrows(IllegalArgumentException::class.java){r.modify(r.global,"d","Set",fake)}
            assertEquals(0,r.dictionary(r.global,"d").definition.dictionary!!.entries.size)
        }
    }

}
