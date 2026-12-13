package com.hewei.hukori.runtime

import com.hewei.hukori.files.FileManager
import com.hewei.hukori.model.*
import java.util.concurrent.CountDownLatch
import org.junit.Assert.*
import org.junit.Test
import org.mozilla.javascript.*
import org.mozilla.javascript.Function
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class NativeFilesTest {
    private fun withManager(block:(File,FileManager,List<Process>)->Unit) {
        val root=Files.createTempDirectory("hukori-native-js-").toFile()
        val children=CopyOnWriteArrayList<Process>()
        val manager=FileManager({ProcessBuilder(System.getProperty("hukori.files.worker")).start().also{children+=it}}, {it.startsWith(root.path)},false)
        try { block(root,manager,children) }
        finally { manager.close();assertTrue(manager.awaitClosed(10000));assertTrue(children.none{it.isAlive});root.deleteRecursively() }
    }
    @Test fun originalListingScriptWorksInMutableAndFrozenScopes()=withManager { root,manager,children ->
        File(root,"你好.txt").writeText("first");File(root,"two.txt").writeText("second");File(root,"subdir").mkdir()
        val source="""
            (function () {
                var scanPath = String(path);
                var scanItems = new java.io.File(scanPath).listFiles();
                if (scanItems === null) { throw new Error("目录不存在或无法读取：" + scanPath); }
                var scanNames = [];
                for (var scanIndex = 0; scanIndex < scanItems.length; scanIndex++) {
                    if (scanItems[scanIndex].isFile()) scanNames.push(String(scanItems[scanIndex].getName()));
                }
                return scanNames.sort().join("\n");
            })();
        """.trimIndent()
        RhinoEngine(ScriptOptimization.SAFE,manager).use { engine ->
            for(frozen in listOf(false,true)) {
                val token=RunToken(frozen);engine.prepareEnvironment(token)
                assertEquals("two.txt\n你好.txt",engine.evaluate(source,mapOf("path" to root.path),token))
            }
        }
        assertEquals(1,children.size)
    }
    @Test fun actualRhinoConstructorsFiltersAndStreamsPreserveJavaSemantics()=withManager { root,manager,children ->
        val source="""
            (function(){
                var dir=new java.io.File(path,"nested");if(!dir.mkdirs())throw Error("mkdir");
                var first=new java.io.File(dir,"original.txt");
                var writer=new java.io.BufferedWriter(new java.io.FileWriter(first));
                try{writer.write("你好\nline");}finally{writer.close();}
                var append=new java.io.FileOutputStream(first,true);
                try{append.write(new java.lang.String("+").getBytes("UTF-8"));}finally{append.close();}
                var reader=new java.io.BufferedReader(new java.io.FileReader(first));
                try{if(String(reader.readLine())!=="你好" || String(reader.readLine())!=="line+")throw Error("read");}finally{reader.close();}
                var copy=new java.io.File(dir,"copy.txt");
                var input=new java.io.FileInputStream(first),output=new java.io.FileOutputStream(copy);
                try {var buf=java.lang.reflect.Array.newInstance(java.lang.Byte.TYPE,1024),n;while((n=input.read(buf))!==-1)output.write(buf,0,n);}
                finally{input.close();output.close();}
                if(copy.length()!==first.length())throw Error("copy");
                var names=dir.list(new java.io.FilenameFilter({accept:function(d,n){return String(n)==="copy.txt";}}));
                if(names.length!==1)throw Error("filter");
                var renamed=new java.io.File(dir,"renamed.txt");if(!copy.renameTo(renamed))throw Error("rename");
                if(!first.delete() || !renamed.delete() || !dir.delete())throw Error("delete");
                return "ok";
            })();
        """.trimIndent()
        RhinoEngine(ScriptOptimization.SAFE,manager).use { engine ->
            for(frozen in listOf(false,true))assertEquals("ok",engine.evaluate(source,mapOf("path" to root.path),RunToken(frozen)))
        }
        assertEquals(1,children.size);assertTrue(root.listFiles()!!.isEmpty())
    }
    @Test fun compiledJavaInteropUsesSameAdapter()=withManager { root,manager,children ->
        File(root,"a").writeText("x")
        var generatedBytes=0
        val factory=object:ContextFactory(){
            override fun createClassLoader(parent:ClassLoader):GeneratedClassLoader=object:DefiningClassLoader(parent){
                override fun defineClass(name:String,bytes:ByteArray):Class<*> {generatedBytes+=bytes.size;return super.defineClass(name,bytes)}
            }
        }
        val cx=factory.enterContext()
        try {
            cx.applicationClassLoader=RhinoEngine::class.java.classLoader;cx.setInterpretedMode(false)
            val scope=ImporterTopLevel(cx)
            ScriptableObject.putProperty(scope,"path",root.path)
            val script=cx.compileString("new java.io.File(path).listFiles()[0].length()","compiled-files.js",1,null)
            assertTrue("compiled bytecode must actually be loaded",generatedBytes>0)
            assertEquals("1",RuntimeFileCalls.enter(manager,RunToken()){Context.toString(script.exec(cx,scope))})
        }finally{Context.exit()}
        assertEquals(1,children.size)
    }
    @Test fun savedFunctionsObtainFreshOwnerAndUseCurrentCancellation()=withManager { root,manager,children ->
        File(root,"saved").writeText("x")
        val cx=Context.enter();val fn:Function
        try {
            cx.setInterpretedMode(true);cx.applicationClassLoader=RhinoEngine::class.java.classLoader
            val scope=ImporterTopLevel(cx);RuntimeFileCalls.associate(scope,manager)
            ScriptableObject.putProperty(scope,"path",root.path)
            fn=cx.evaluateString(scope,"(function(){return new java.io.File(path,'saved').length();})","saved-files.js",1,null) as Function
        }finally{Context.exit()}
        repeat(3){assertEquals("1",Context.toString(SavedJsCalls.call(fn,null,emptyArray(),RunToken())))}
        assertThrows(java.util.concurrent.CancellationException::class.java){SavedJsCalls.call(fn,null,emptyArray(),RunToken().apply{cancelled=true})}
        assertFalse(HukoriJavaIo.active());assertEquals(1,children.size)
    }
    @Test fun nestedSavedCallCannotBorrowTheParentsUncancelledFileToken()=withManager { root,manager,children ->
        val cx=Context.enter();val child=RunToken();val fn:Function
        try {
            cx.setInterpretedMode(true);cx.applicationClassLoader=RhinoEngine::class.java.classLoader
            val scope=ImporterTopLevel(cx);RuntimeFileCalls.associate(scope,manager)
            ScriptableObject.putProperty(scope,"path",root.path)
            ScriptableObject.putProperty(scope,"cancel",Context.javaToJS(Runnable { child.cancelled=true },scope))
            fn=cx.evaluateString(scope,"(function(){cancel.run();new java.io.File(path,'late-write').createNewFile();})","child-files.js",1,null) as Function
        }finally{Context.exit()}
        RuntimeFileCalls.enter(manager,RunToken()) {
            assertThrows(Exception::class.java){SavedJsCalls.call(fn,null,emptyArray(),child)}
        }
        assertFalse(File(root,"late-write").exists());assertEquals(0,children.size);assertFalse(HukoriJavaIo.active())
    }
    @Test fun actualRuleConditionsAndActionsUseSameFileManager()=withManager { root,manager,_ ->
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { base ->
            val host=object:RuntimeHost by base { override fun files()=manager }
            val fixture=File(root,"condition").apply{writeText("test")}
            fun run(source:String):ExecutionRecord {
                val done=CountDownLatch(1);var record:ExecutionRecord?=null
                RuleEngine("native-files",host=host,changed={if(it.status!=RunStatus.RUNNING){record=it;done.countDown()}}).use { engine ->
                    val rule=RuleDefinition(hook=null,conditions=listOf(ScriptNode(source=source)),actions=listOf(
                        ScriptNode(source="new java.io.File('${fixture.path}').length()",outputKey="size")))
                    engine.prepareRule(rule);engine.run(rule);assertTrue(done.await(10,TimeUnit.SECONDS))
                }
                return requireNotNull(record)
            }
            val matched=run("new java.io.File('${fixture.path}').isFile()")
            assertEquals(matched.error,RunStatus.SUCCESS,matched.status);assertEquals("4",matched.steps.last().output["size"])
            val rejected=run("new java.io.File('${fixture.path}-missing').exists()")
            assertTrue(rejected.steps.none{it.output.containsKey("size")})
            val failed=run("new java.io.FileInputStream('${fixture.path}-missing').read()")
            assertEquals(RunStatus.FAILED,failed.status)
        }
    }
    @Test fun javaTransferToFromRhinoUsesRemoteStreamsAndReturnsActualCount()=withManager { root,manager,_ ->
        val data=ByteArray(9*1024*1024+31).also{java.util.Random(42).nextBytes(it)}
        File(root,"src").writeBytes(data)
        RhinoEngine(ScriptOptimization.SAFE,manager).use { engine ->
            val source="""(function(){var i=new java.io.FileInputStream(new java.io.File(path,"src"));
                var o=new java.io.FileOutputStream(new java.io.File(path,"dst"));
                try{return i.transferTo(o);}finally{i.close();o.close();}})();"""
            for(frozen in listOf(false,true)) {
                assertEquals(data.size.toString(),engine.evaluate(source,mapOf("path" to root.path),RunToken(frozen)))
                assertArrayEquals(data,File(root,"dst").readBytes())
            }
        }
    }
    @Test fun scriptFailureRestoresAdapterAndDoesNotLaunchForOrdinaryJava()=withManager { root,manager,children ->
        RhinoEngine(ScriptOptimization.SAFE,manager).use { engine ->
            assertEquals("a",engine.evaluate("new java.io.File('a').getPath()",emptyMap(),RunToken()))
            assertEquals(0,children.size)
            assertThrows(Exception::class.java){engine.evaluate("new java.io.File(path).listFiles();throw Error('expected');",mapOf("path" to root.path),RunToken())}
            assertFalse(HukoriJavaIo.active())
            assertEquals("0",engine.evaluate("new java.io.File(path).listFiles().length",mapOf("path" to root.path),RunToken()))
        }
        assertEquals(1,children.size)
    }
}
