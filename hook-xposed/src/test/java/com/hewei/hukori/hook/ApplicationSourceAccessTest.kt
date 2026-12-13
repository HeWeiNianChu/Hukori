package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import org.junit.Assert.*
import org.junit.Test

class ApplicationSourceAccessTest {
    open class Record { @JvmField var count=7; fun readCount():Int=count }
    class VendorRecord:Record()
    private val owner=Record::class.java.name
    private val method=SystemMethodDescriptor(owner,"readCount",emptyList(),"int")
    private fun group(fieldType:String="int")=ApplicationSourceContracts.Group(
        listOf(ApplicationSourceContracts.Method("read",listOf(method))),
        listOf(ApplicationSourceContracts.Field(owner,"count",listOf(fieldType))))
    @Test fun preparationFailureIsLocalAndCallbacksOnlyUsePreparedMembers() {
        var batches=0
        val access=ApplicationSourceAccess(javaClass.classLoader!!,mapOf("ok" to group(),"bad" to group("long"))) { specs ->
            batches++;specs.associateWith {runCatching {it.resolve(javaClass.classLoader!!,javaClass.classLoader)}}
        }
        access.prepare(setOf("ok","bad"))
        access.requireReady("ok")
        assertThrows(IllegalStateException::class.java) {access.requireReady("bad")}
        val record=VendorRecord()
        assertEquals(7,access.get(record,"count"));record.count=11
        assertEquals(11,access.call(record,"readCount"))
        assertThrows(IllegalStateException::class.java) {access.get(record,"unprepared")}
        access.prepare(setOf("ok"));assertEquals(1,batches)
        access.close()
        assertThrows(IllegalStateException::class.java) {access.call(record,"readCount")}
    }
    @Test fun failedDexAndLoaderValidationNeverPublishesPartiallyPreparedFields() {
        val access=ApplicationSourceAccess(javaClass.classLoader!!,mapOf("bad" to group())) { specs ->
            specs.associateWith {Result.failure(IllegalStateException("loader_mismatch"))}
        }
        access.prepare(setOf("bad"))
        assertThrows(IllegalStateException::class.java) {access.requireReady("bad")}
        assertThrows(IllegalStateException::class.java) {access.get(Record(),"count")}
    }

    private fun access(contract:ApplicationSourceContracts.Group)=ApplicationSourceAccess(
        javaClass.classLoader!!,mapOf("source" to contract)) { specs ->
        specs.associateWith { runCatching { it.resolve(javaClass.classLoader!!,Record::class.java.classLoader) } }
    }
    @Test fun incompleteModernLayoutSelectsTheWholeLegacyLayoutAndBindsFieldAliases() {
        val modern=group().copy(layout="modern",fields=group().fields+ApplicationSourceContracts.Field(owner,"unavailable",listOf("int")))
        val legacy=group().copy(layout="legacy",methods=emptyList(),fields=listOf(
            ApplicationSourceContracts.Field(VendorRecord::class.java.name,"count",listOf("int"),"readCount")))
        access(modern.copy(alternatives=listOf(legacy))).use { a ->
            a.prepare(setOf("source"));a.requireReady("source")
            assertEquals("legacy",a.layout("source"));assertFalse(a.hasMethod("source","read"))
            val record=VendorRecord();assertEquals(7,a.call(record,"readCount"))
            record.count=29;assertEquals(29,a.get(record,"readCount"))
            assertThrows(IllegalStateException::class.java){a.get(record,"count")}
        }
    }
    @Test fun twoCompleteLayoutsAndZeroLayoutsRejectWithoutPublishingAnyMember() {
        listOf(group().copy(alternatives=listOf(group().copy(layout="other"))),group("long")).forEach { contract ->
            access(contract).use { a ->
                a.prepare(setOf("source"))
                assertThrows(IllegalStateException::class.java){a.requireReady("source")}
                assertThrows(IllegalStateException::class.java){a.call(Record(),"readCount")}
                assertThrows(IllegalStateException::class.java){a.get(Record(),"count")}
            }
        }
    }
    @Test fun knownForwardingMethodDisablesTheOldLayoutEvenWhenItsMembersStillExist() {
        val legacy=group().copy(layout="legacy",absentMethods=listOf(method))
        access(group().copy(layout="modern",alternatives=listOf(legacy))).use { a ->
            a.prepare(setOf("source"));assertEquals("modern",a.layout("source"))
        }
        val wrongReturn=method.copy(result="long")
        access(group().copy(absentMethods=listOf(wrongReturn))).use { a ->
            a.prepare(setOf("source"));a.requireReady("source")
        }
    }
    abstract class AbstractOwner { abstract fun readCount():Int }
    class MigratedOwner { fun movedCount():Int=37 }
    @Test fun abstractDeclarationCannotHideAConcreteMethodInAnotherClass() {
        val abstract=SystemMethodDescriptor(AbstractOwner::class.java.name,"readCount",emptyList(),"int")
        val moved=SystemMethodDescriptor(MigratedOwner::class.java.name,"movedCount",emptyList(),"int")
        val contract=ApplicationSourceContracts.Group(listOf(ApplicationSourceContracts.Method("count",listOf(abstract,moved))),emptyList())
        access(contract).use { a ->
            a.prepare(setOf("source"));a.requireReady("source")
            assertEquals(MigratedOwner::class.java,a.method("source","count").declaringClass)
            assertEquals(37,a.call(MigratedOwner(),"count"))
        }
    }
}
