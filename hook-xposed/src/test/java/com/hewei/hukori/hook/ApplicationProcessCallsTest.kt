package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class ApplicationProcessCallsTest {
    class App
    class Hosting
    class Record
    open class Base {
        var arguments = emptyList<Any>()
        val record = Record()
    }
    class Legacy : Base() {
        fun startProcessLocked(name:String,app:App,dead:Boolean,flags:Int,hosting:Hosting,boot:Boolean,isolated:Boolean,keep:Boolean):Record {
            arguments=listOf(name,app,dead,flags,hosting,boot,isolated,keep);return record
        }
        fun getProcessRecordLocked(name:String,uid:Int,keep:Boolean):Record { arguments=listOf(name,uid,keep);return record }
    }
    class Intermediate : Base() {
        fun startProcessLocked(name:String,app:App,dead:Boolean,flags:Int,hosting:Hosting,zygote:Int,boot:Boolean,isolated:Boolean,keep:Boolean):Record {
            arguments=listOf(name,app,dead,flags,hosting,zygote,boot,isolated,keep);return record
        }
        fun getProcessRecordLocked(name:String,uid:Int,keep:Boolean):Record { arguments=listOf(name,uid,keep);return record }
    }
    class Current : Base() {
        fun startProcessLocked(name:String,app:App,dead:Boolean,flags:Int,hosting:Hosting,zygote:Int,boot:Boolean,isolated:Boolean):Record {
            arguments=listOf(name,app,dead,flags,hosting,zygote,boot,isolated);return record
        }
        fun getProcessRecordLocked(name:String,uid:Int):Record { arguments=listOf(name,uid);return record }
    }
    class Vendor : Base() {
        fun startProcessLocked(name:String,app:App,dead:Boolean,flags:Int,hosting:Hosting,zygote:Int,boot:Boolean,isolated:Boolean,caller:String):Record {
            arguments=listOf(name,app,dead,flags,hosting,zygote,boot,isolated,caller);return record
        }
        fun getProcessRecordLocked(name:String,uid:Int):Record {arguments=listOf(name,uid);return record}
    }
    open class LegacyPackages { fun getPackageList():Array<String>?=null }
    class InheritedPackages:LegacyPackages()
    class PscPackages { fun getProcessPackageNames()=arrayOf("com.example","com.example.shared") }
    @Test fun packageAccessorSupportsRenamingInheritanceAndEmptyMembership() {
        assertTrue(ApplicationProcessPackages(InheritedPackages::class.java).names(InheritedPackages()).isEmpty())
        assertArrayEquals(arrayOf("com.example","com.example.shared"),ApplicationProcessPackages(PscPackages::class.java).names(PscPackages()))
        assertThrows(IllegalArgumentException::class.java) {ApplicationProcessPackages(Any::class.java)}
    }
    @Test fun actualAdapterPreservesFlagsAndArgumentMeaningForEverySignature() {
        for(service in listOf(Legacy(),Intermediate(),Current(),Vendor())) {
            val app=App();val hosting=Hosting()
            val calls=ApplicationProcessCalls(service,service,Record::class.java,App::class.java,Hosting::class.java)
            assertSame(service.record,calls.existing("com.example:worker",10001))
            assertEquals(if(service is Current || service is Vendor)listOf("com.example:worker",10001)else listOf("com.example:worker",10001,true),service.arguments)
            assertSame(service.record,calls.start("com.example:worker",app,hosting,"android"))
            val tail=when(service) { is Vendor->listOf(0,false,false,"android");is Current->listOf(0,false,false);is Intermediate->listOf(0,false,false,true);else->listOf(false,false,true) }
            assertEquals(listOf("com.example:worker",app,false,4,hosting)+tail,service.arguments)
        }
    }
    @Test fun unsupportedContractFailsBeforeAnActionIsSubmitted() {
        assertThrows(IllegalArgumentException::class.java) {
            ApplicationProcessCalls(Any(),Any(),Record::class.java,App::class.java,Hosting::class.java)
        }
    }
}
