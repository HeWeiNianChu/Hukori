package com.hewei.hukori.hook

import com.hewei.hukori.runtime.*
import org.junit.Assert.*
import org.junit.Test

class RunningProcessReaderTest {
    open class Base {
        @JvmField var uid = 10123
        @JvmField var mKilled = false
    }
    class Record : Base() {
        @JvmField var mPid = 100
        var crashing = false; var anr = false
        var packages: Array<String>? = arrayOf("com.hewei.fixture")
        fun getPackageList(): Array<String>? = packages
    }
    class Pids(val rows: MutableList<Record>) {
        fun size() = rows.size
        fun valueAt(index: Int) = rows[index]
    }
    class Owner {
        @JvmField val mProcLock: Any = Any()
        @JvmField val mPidsSelfLocked = Pids(mutableListOf())
    }
    @Test fun includesAnrAndCrashingProcessesButExcludesDeadAndOtherUsersWithInheritedFields() {
        val owner = Owner(); val reader = RunningProcessReader(owner, Record::class.java)
        val anr = Record().apply { this.anr = true }
        val crash = Record().apply { crashing = true }
        owner.mPidsSelfLocked.rows += listOf(anr, crash, Record().apply { mKilled = true }, Record().apply { mPid = 0 }, Record().apply { uid = 1010123 })
        assertEquals(2, reader.read(0).size)
        assertTrue(SystemStateRuntime.running(reader.read(0), "com.hewei.fixture", 0))
        anr.mKilled = true; crash.mKilled = true
        assertFalse(SystemStateRuntime.running(reader.read(0), "com.hewei.fixture", 0))
        crash.mKilled = false; crash.packages = null
        assertThrows(CapabilityUnavailable::class.java) { reader.read(0) }
    }
    @Test fun unknownLiveProcessIdentityIsUnavailableBeforeUserFiltering() {
        val owner = Owner(); val reader = RunningProcessReader(owner, Record::class.java)
        val record = Record().apply { uid = -1 }
        owner.mPidsSelfLocked.rows += record
        for(user in listOf(0, 10)) assertThrows(CapabilityUnavailable::class.java) { reader.read(user) }
        record.uid = 10123; record.packages = arrayOf("")
        assertThrows(CapabilityUnavailable::class.java) { reader.read(0) }
        record.mKilled = true
        assertTrue(reader.read(0).isEmpty())
    }
    class RenamedRecord : Base() {
        @JvmField var mPid = 200
        fun getProcessPackageNames(): Array<String> = arrayOf("com.hewei.fixture", "com.hewei.shared")
    }
    class RenamedPids {
        fun size() = 1
        fun valueAt(index: Int): RenamedRecord { require(index == 0); return RenamedRecord() }
    }
    class RenamedOwner {
        @JvmField val mProcLock = Any()
        @JvmField val mPidsSelfLocked = RenamedPids()
    }
    @Test fun renamedPackageGetterRetainsAllPackageNamesAndInheritedIdentity() {
        val rows = RunningProcessReader(RenamedOwner(), RenamedRecord::class.java).read(0)
        assertEquals(listOf("com.hewei.fixture", "com.hewei.shared"), rows.single().packages)
        assertTrue(SystemStateRuntime.running(rows, "com.hewei.shared", 0))
    }

}
