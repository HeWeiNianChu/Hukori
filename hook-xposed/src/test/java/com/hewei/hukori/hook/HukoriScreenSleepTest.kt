package com.hewei.hukori.hook

import android.util.SparseArray
import com.hewei.hukori.model.DeviceDisplay
import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],manifest=Config.NONE)
class HukoriScreenSleepTest {
    private val display=DeviceDisplay("physical:1","main",0,1,true,true)
    class Group(val id:Int) { var state=1;fun getGroupId()=id }
    class Groups {
        @JvmField val mLock=Any()
        @JvmField val mPowerGroups=SparseArray<Group>().apply { put(5,Group(5)) }
        fun getWakefulnessLocked(id:Int)=mPowerGroups[id].state
    }
    class Mapper(@JvmField val mLock:Any) { @JvmField val mDisplayGroupInfos=SparseArray<Int>().apply { put(5,1) } }
    class Mapped {
        @JvmField val mLock=Any()
        @JvmField val mDisplayGroupPowerStateMapper=Mapper(mLock)
        fun getWakefulnessLocked(id:Int):Int=requireNotNull(mDisplayGroupPowerStateMapper.mDisplayGroupInfos[id])
    }
    class Single { @JvmField val mLock=Any();@JvmField var mWakefulnessRaw=1 }
    class Unknown { @JvmField val mLock=Any() }
    class Ambiguous { @JvmField val mLock=Any();@JvmField val mWakefulness=1;@JvmField val mWakefulnessRaw=1 }
    @Test fun groupRequiresTheActualCommittedReceiverAndActualLock() {
        val owner=Groups();val source=HukoriScreenSleep(owner,{ 5 }) { Group::class.java }
        assertEquals(HukoriWakefulnessProfile.GROUP,source.profile);assertEquals(5,source.group(display));source.requireInteractive(5)
        val group=owner.mPowerGroups[5]
        synchronized(owner.mLock) {
            group.state=3
            assertNull(source.committed(group,listOf(3),false))
            assertNull(source.committed(Group(5),listOf(3),true))
            assertNull(source.committed(group,listOf(0),true))
            assertEquals(5,source.committed(group,listOf(3),true))
        }
        assertThrows(IllegalStateException::class.java) { source.committed(group,listOf(3),true) }
        assertThrows(CapabilityUnavailable::class.java) { source.requireInteractive(5) }
        owner.mPowerGroups.clear();assertThrows(CapabilityUnavailable::class.java) { source.group(display) }
    }
    @Test fun mapperUsesGroupThenWakefulnessAndDoesNotGuessGroupZero() {
        val owner=Mapped();val source=HukoriScreenSleep(owner,{ 5 })
        assertEquals(HukoriWakefulnessProfile.MAPPER,source.profile);assertEquals(5,source.group(display))
        synchronized(owner.mLock) {
            owner.mDisplayGroupPowerStateMapper.mDisplayGroupInfos.put(5,0)
            assertNull(source.committed(owner,listOf(5,0),true))
            assertNull(source.committed(owner.mDisplayGroupPowerStateMapper,listOf(5,0),false))
            assertEquals(5,source.committed(owner.mDisplayGroupPowerStateMapper,listOf(5,0),true))
        }
        assertThrows(CapabilityUnavailable::class.java) { HukoriScreenSleep(owner,{ -1 }).group(display) }
    }
    @Test fun singleUsesCommittedStateForVoidReturnAndRejectsUnknownLayouts() {
        val owner=Single();val source=HukoriScreenSleep(owner,{ error("single has no per-display group API") })
        assertEquals(HukoriWakefulnessProfile.SINGLE,source.profile);assertEquals(0,source.group(display))
        synchronized(owner.mLock) {
            assertNull(source.committed(owner,listOf(0),null));owner.mWakefulnessRaw=0
            assertEquals(0,source.committed(owner,listOf(0),null));assertNull(source.committed(Single(),listOf(0),null))
        }
        assertThrows(CapabilityUnavailable::class.java) { source.group(display.copy(logicalId=null)) }
        assertThrows(IllegalStateException::class.java) { HukoriScreenSleep(Unknown(),{ 0 }) }
        assertThrows(IllegalStateException::class.java) { HukoriScreenSleep(Ambiguous(),{ 0 }) }
    }
}
