package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemDexResolver
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery
import com.hewei.hukori.discovery.SystemDexScanner
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SystemSourceMethodsTest {
    class ParentTarget { fun event():Int=10 }
    class MovedTarget { fun event():Int=17 }
    class Trace
    class OnePhase { fun phase(value:Int)=value }
    class TwoPhase { fun phase(trace:Trace,value:Int)=value }
    private fun descriptor(type:Class<*>)=SystemMethodDescriptor(type.name,"event",emptyList(),"int")
    private fun file(root:File,name:String,marker:Int)=File(root,name).apply {
        writeBytes("dex\n039\u0000".toByteArray()+ByteArray(104)+byteArrayOf(marker.toByte()))
    }
    private fun scenario(block:(File)->Unit) {
        val root=Files.createTempDirectory("hukori-source-methods").toFile()
        try {block(root)} finally {root.deleteRecursively()}
    }
    @Test fun preparationUsesTheActualDeclaringLoaderEvenWhenTheCallerDelegatesToAParent() = scenario { root ->
        val name=MovedTarget::class.java.name
        val bytes=MovedTarget::class.java.getResourceAsStream("/"+name.replace('.','/')+".class")!!.use {it.readBytes()}
        val parent=javaClass.classLoader!!
        val child=object:ClassLoader(parent) {
            override fun loadClass(className:String,resolve:Boolean):Class<*> {
                if(className!=name)return super.loadClass(className,resolve)
                return findLoadedClass(className) ?: defineClass(className,bytes,0,bytes.size)
            }
        }
        val parentFile=file(root,"parent-module.dex",1);val childFile=file(root,"moved-module.dex",2)
        val old=descriptor(ParentTarget::class.java);val moved=descriptor(MovedTarget::class.java)
        val paths=ArrayList<ClassLoader?>()
        val scanner=SystemDexResolver(File(root,"cache")){data,query ->
            val target=if(data.last()==1.toByte())old else moved
            if(query.declaringClass==target.owner)listOf(target) else emptyList()
        }
        val methods=SystemSourceMethods(child,scanner,{""}) { actual ->
            paths+=actual
            when(actual){parent->listOf(parentFile);child->listOf(childFile);else->error("unexpected loader")}
        }
        val results=methods.prepare(listOf(old,moved,old.copy(owner="missing.Owner")))
        assertSame(parent,results.getValue(old).getOrThrow().declaringClass.classLoader)
        assertSame(child,results.getValue(moved).getOrThrow().declaringClass.classLoader)
        assertEquals(setOf(parent,child),paths.toSet())
        assertTrue(results.getValue(old.copy(owner="missing.Owner")).isFailure)
    }
    @Test fun singleAndDoubleParameterBootShapesBindWithoutAnSdkSelector() = scenario { root ->
        val source=file(root,"services.dex",1)
        val shapes=listOf(
            SystemMethodDescriptor(OnePhase::class.java.name,"phase",listOf("int"),"int"),
            SystemMethodDescriptor(TwoPhase::class.java.name,"phase",listOf(Trace::class.java.name,"int"),"int"))
        shapes.forEach { target ->
            val scanner=SystemDexResolver(File(root,"cache")){_,_->listOf(target)}
            val methods=SystemSourceMethods(javaClass.classLoader!!,scanner,{"fixture"}){listOf(source)}
            val unavailable=target.copy(parameters=listOf("long"))
            val method=methods.serviceVariant("boot",listOf(unavailable,target))
            val receiver=method.declaringClass.getDeclaredConstructor().newInstance()
            assertEquals(1000,if(method.parameterCount==1)method.invoke(receiver,1000) else method.invoke(receiver,Trace(),1000))
            assertThrows(IllegalStateException::class.java){methods.serviceVariant("ambiguous",listOf(target,target))}
        }
    }
    @Test fun explicitInputOutsideTheActualLoaderIsRejectedBeforeScanning() = scenario { root ->
        val loaded=file(root,"loaded.dex",1);val unrelated=file(root,"unrelated.dex",2)
        val target=descriptor(ParentTarget::class.java)
        val query=SystemMethodQuery("test",target.owner,target.name,target.result,listOf(target.parameters))
        val methods=SystemSourceMethods(javaClass.classLoader!!,SystemDexResolver(File(root,"cache")){_,_->error("must not scan")},{"build"}){listOf(loaded)}
        assertThrows(IllegalStateException::class.java){methods.resolve(query,listOf(unrelated),javaClass.classLoader!!,javaClass.classLoader)}
    }
    @Test fun serviceBatchSharesPreparationRejectsNonuniqueContractsAndRechecksChangedInputs() = scenario { root ->
        val source=file(root,"services.dex",1)
        val descriptors=listOf(descriptor(ParentTarget::class.java),descriptor(MovedTarget::class.java))
        val queries=descriptors.map { SystemMethodQuery(it.owner,it.owner,it.name,it.result,listOf(it.parameters)) }
        var batches=0;var captures=0
        val scanner=object:SystemDexScanner {
            override fun scan(bytes:ByteArray,query:SystemMethodQuery):List<SystemMethodDescriptor> = error("batch expected")
            override fun scanBatch(bytes:ByteArray,queries:List<SystemMethodQuery>):Map<SystemMethodQuery,Result<List<SystemMethodDescriptor>>> {
                batches++
                return queries.associateWith { q -> Result.success(descriptors.filter { it.owner==q.declaringClass }.flatMap {
                    when(bytes.last().toInt()) { 1->listOf(it);2->emptyList();else->listOf(it,it) }
                }) }
            }
        }
        val methods=SystemSourceMethods(javaClass.classLoader!!,SystemDexResolver(File(root,"cache"),scanner),{"fixture"}) { captures++;listOf(source) }
        val cold=methods.services(queries)
        assertEquals(2,cold.size);assertEquals(1,batches);assertEquals(1,captures)
        assertEquals(cold,methods.services(queries));assertEquals(1,batches);assertEquals(2,captures)
        val stamp=source.lastModified()
        source.writeBytes(source.readBytes().apply { this[lastIndex]=2 });source.setLastModified(stamp)
        assertTrue(assertThrows(IllegalStateException::class.java){methods.services(queries)}.message!!.startsWith("method_not_found"))
        source.writeBytes(source.readBytes().apply { this[lastIndex]=3 });source.setLastModified(stamp)
        assertTrue(assertThrows(IllegalStateException::class.java){methods.services(queries)}.message!!.startsWith("ambiguous_method"))
        assertEquals(3,batches)
    }
    @Test fun serviceBatchCannotPublishWhenInputsChangeDuringItsScan() = scenario { root ->
        val source=file(root,"services.dex",1);val target=descriptor(ParentTarget::class.java)
        val query=SystemMethodQuery("changing",target.owner,target.name,target.result,listOf(target.parameters))
        val stamp=source.lastModified()
        val resolver=SystemDexResolver(File(root,"cache")) { _, _ ->
            source.writeBytes(source.readBytes().apply { this[lastIndex]=2 });source.setLastModified(stamp);listOf(target)
        }
        val methods=SystemSourceMethods(javaClass.classLoader!!,resolver,{"fixture"}){listOf(source)}
        assertThrows(IllegalStateException::class.java){methods.services(listOf(query))}
    }
}
