package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.SystemStateRuntime
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class FocusedTaskIdentityReaderTest {
    companion object {
        private const val PACKAGE = "com.hewei.hukori.fixture"
        private fun activity(uid: Int) = ActivityInfo().apply {
            packageName = PACKAGE
            applicationInfo = ApplicationInfo().apply { packageName = PACKAGE; this.uid = uid }
        }
        private fun component() = ComponentName(PACKAGE, "$PACKAGE.Activity")
    }
    open class Task {
        @JvmField var taskId = 17
        @JvmField var userId = 0 // Deliberately different from the top Activity's profile.
        @JvmField var topActivity: ComponentName? = component()
    }
    class Modern : Task() { @JvmField var topActivityInfo: ActivityInfo? = activity(1_010_123) }
    class Legacy : Task() {
        @JvmField var taskIds = intArrayOf(17)
        @JvmField var taskUserIds = intArrayOf(0)
    }
    class WindowLock
    class Service {
        @JvmField val mGlobalLock = WindowLock()
        @JvmField var mRootActivityContainer: Root? = Root(mGlobalLock)
        fun getTopDisplayFocusedStack(): Stack? { check(Thread.holdsLock(mGlobalLock)); return mRootActivityContainer?.getTopDisplayFocusedStack() }
    }
    class Root(private val lock: WindowLock) {
        var stack: Stack? = Stack(lock)
        fun getTopDisplayFocusedStack(): Stack? { check(Thread.holdsLock(lock)); return stack }
    }
    class Stack(private val lock: WindowLock) {
        @JvmField var mStackId = 7
        @JvmField var mCurrentUser = 0
        var record: Record? = Record()
        fun topRunningActivityLocked(): Record? { check(Thread.holdsLock(lock)); return record }
    }
    open class RelocatedTask(private val lock: WindowLock) {
        @JvmField var mTaskId = 23
        fun topRunningActivity(): Record { check(Thread.holdsLock(lock)); return Record() }
        fun topRunningActivityLocked(): Record = error("The selected modern getter must be used")
    }
    class RelocatedStack(lock: WindowLock) : RelocatedTask(lock)
    class RelocatedService {
        @JvmField val mGlobalLock = WindowLock()
        fun getTopDisplayFocusedStack(): RelocatedStack { check(Thread.holdsLock(mGlobalLock)); return RelocatedStack(mGlobalLock) }
    }
    class Record {
        @JvmField var info: ActivityInfo? = activity(1_010_123)
        @JvmField var intent: Intent? = Intent().setComponent(component())
    }
    private fun legacy(service: Any) = LegacyFocusedTaskIdentityReader(service) { name ->
        when(name) {
            "com.android.server.wm.ActivityTaskManagerService" -> Service::class.java
            "com.android.server.wm.RootActivityContainer" -> Root::class.java
            "com.android.server.wm.ActivityStack" -> Stack::class.java
            "com.android.server.wm.ActivityRecord" -> Record::class.java
            "com.android.server.wm.WindowManagerGlobalLock" -> WindowLock::class.java
            else -> error(name)
        }
    }
    @Test fun nestedRootUsesActivityUidAndCannotStopSamePackageInTheRootUser() {
        val row = Modern(); val reader = FocusedTaskIdentityReader(Modern::class.java)
        val value = reader.read(row)
        assertTrue(reader.hasActivityIdentity)
        assertEquals(10, value.user); assertEquals(1_010_123, value.uid); assertEquals(17, value.task)
        var writes = 0
        assertThrows(IllegalArgumentException::class.java) {
            SystemStateRuntime.stopForeground<ApplicationTaskAccess.Foreground>({ reader.read(row) }, { require(it.user == 0) }, {}) { writes++ }
        }
        assertEquals(0, writes)
    }
    @Test fun redactedMissingOrConflictingActivityIdentityNeverFallsBackToRootUser() {
        val row = Modern(); val reader = FocusedTaskIdentityReader(Modern::class.java)
        for(info in listOf(null, ActivityInfo(), activity(-1), activity(10123).apply { packageName = "other" },
            activity(10123).apply { applicationInfo.packageName = "other" })) {
            row.topActivityInfo = info
            assertThrows(CapabilityUnavailable::class.java) { reader.read(row) }
        }
        row.topActivityInfo = activity(10123); row.topActivity = null
        assertThrows(CapabilityUnavailable::class.java) { reader.read(row) }
    }
    @Test fun uidChangesDuringForegroundRecheckBlockTheWrite() {
        val row = Modern(); val reader = FocusedTaskIdentityReader(Modern::class.java)
        var reads = 0; var writes = 0
        assertThrows(CapabilityUnavailable::class.java) {
            SystemStateRuntime.stopForeground<ApplicationTaskAccess.Foreground>({
                if(reads++ > 0) row.topActivityInfo = activity(1_010_124)
                reader.read(row)
            }, {}, {}) { writes++ }
        }
        assertEquals(0, writes)
    }
    @Test fun legacyTaskUserArraysCannotProveTheTopActivityUser() {
        val reader = FocusedTaskIdentityReader(Legacy::class.java)
        assertFalse(reader.hasActivityIdentity)
        assertThrows(CapabilityUnavailable::class.java) { reader.read(Legacy()) }
    }
    @Test fun legacyLocalSnapshotReadsActualActivityUidInsideTheWindowLock() {
        val service = Service(); val reader = legacy(service)
        val value = reader.read()
        assertEquals(10, value.user); assertEquals(1_010_123, value.uid); assertEquals(7, value.task)
        assertFalse(Thread.holdsLock(service.mGlobalLock))
    }
    @Test fun legacyMissingOrConflictingRecordsAndRemoteServiceAreUnavailable() {
        val service = Service(); val reader = legacy(service)
        val root = service.mRootActivityContainer!!; val stack = root.stack!!; val record = stack.record!!
        record.info!!.applicationInfo.uid = -1
        assertThrows(CapabilityUnavailable::class.java) { reader.read() }
        record.info = activity(10123).apply { packageName = "other" }
        assertThrows(CapabilityUnavailable::class.java) { reader.read() }
        record.info = null
        assertThrows(CapabilityUnavailable::class.java) { reader.read() }
        record.info = activity(10123); record.intent = null
        assertThrows(CapabilityUnavailable::class.java) { reader.read() }
        stack.record = null
        assertThrows(CapabilityUnavailable::class.java) { reader.read() }
        root.stack = null
        assertThrows(CapabilityUnavailable::class.java) { reader.read() }
        service.mRootActivityContainer = null
        assertThrows(CapabilityUnavailable::class.java) { reader.read() }
        assertThrows(CapabilityUnavailable::class.java) { legacy(Any()) }
    }
    @Test fun legacyStackWithRelocatedTaskMembersUsesTheActualInheritedContract() {
        val service = RelocatedService()
        val reader = LegacyFocusedTaskIdentityReader(service) { name ->
            when(name) {
                "com.android.server.wm.ActivityTaskManagerService" -> RelocatedService::class.java
                "com.android.server.wm.ActivityStack" -> RelocatedStack::class.java
                "com.android.server.wm.ActivityRecord" -> Record::class.java
                "com.android.server.wm.WindowManagerGlobalLock" -> WindowLock::class.java
                else -> error(name)
            }
        }
        val value = reader.read()
        assertEquals(23, value.task); assertEquals(10, value.user); assertEquals(1_010_123, value.uid)
        assertFalse(Thread.holdsLock(service.mGlobalLock))
    }
    @Test fun invalidTaskAndMismatchedRowTypesCannotProduceAnIdentity() {
        val row = Modern(); val reader = FocusedTaskIdentityReader(Modern::class.java)
        row.taskId = -1
        assertThrows(CapabilityUnavailable::class.java) { reader.read(row) }
        assertThrows(CapabilityUnavailable::class.java) { reader.read(Any()) }
    }
}
