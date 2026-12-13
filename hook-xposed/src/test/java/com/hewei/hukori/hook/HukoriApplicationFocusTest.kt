package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class HukoriApplicationFocusTest {
    class Lock
    open class PackageInfo(@JvmField val packageName: String)
    class Info(packageName: String, @JvmField val name: String = "$packageName.MainActivity") : PackageInfo(packageName)
    class Record(@JvmField val mUserId: Int, @JvmField val info: Info)
    class Stack(var top: Record?) { fun topRunningActivityLocked() = top }
    class Display(var focused: Stack?, private val lock: Lock) {
        fun getFocusedStack(): Stack? { check(Thread.holdsLock(lock)); return focused }
    }
    class Root(val displays: Map<Int, Display>, private val lock: Lock) {
        fun getActivityDisplay(id: Int): Display? { check(Thread.holdsLock(lock)); return displays[id] }
    }
    class Atm(@JvmField val mGlobalLock: Lock, @JvmField val mRootActivityContainer: Root)
    class ModernDisplay(@JvmField var mFocusedApp: Record?)
    class ModernRoot(val displays: Map<Int, ModernDisplay>, private val lock: Lock) {
        fun getDisplayContent(id: Int): ModernDisplay? { check(Thread.holdsLock(lock)); return displays[id] }
    }
    class ModernAtm(@JvmField val mGlobalLock: Lock, @JvmField val mRootWindowContainer: ModernRoot)
    private fun type(name: String): Class<*> = when(name.substringAfterLast('.')) {
        "ActivityTaskManagerService" -> Atm::class.java
        "RootActivityContainer" -> Root::class.java
        "RootWindowContainer" -> ModernRoot::class.java
        "DisplayContent" -> ModernDisplay::class.java
        "ActivityDisplay" -> Display::class.java
        "ActivityStack" -> Stack::class.java
        "ActivityRecord" -> Record::class.java
        "ActivityInfo" -> Info::class.java
        "WindowManagerGlobalLock" -> Lock::class.java
        else -> error(name)
    }
    @Test fun oldLayoutReadsTheSelectedDisplayUnderTheActualWindowLock() {
        val lock = Lock()
        val first = Display(Stack(Record(0, Info("personal.app"))), lock)
        val second = Display(Stack(Record(10, Info("work.app"))), lock)
        val reader = HukoriApplicationFocus(Atm(lock, Root(mapOf(0 to first, 3 to second), lock)), ::type)
        assertEquals("work.app", reader.packageName(10, 3))
        assertEquals("work.app.MainActivity", reader.activity(10, 3)?.activityName)
        assertEquals("personal.app", reader.packageName(0, 0))
        assertNull(reader.packageName(0, 3)); assertNull(reader.packageName(0, 9))
        second.focused!!.top = null; assertNull(reader.packageName(10, 3))
        first.focused = null; assertNull(reader.packageName(0, 0))
    }
    @Test fun modernLayoutReadsTheActualFocusedActivityWithoutEnumeratingTasks() {
        val lock = Lock()
        val second = ModernDisplay(Record(10, Info("work.focused")))
        val atm = ModernAtm(lock, ModernRoot(mapOf(0 to ModernDisplay(Record(0, Info("personal.focused"))), 3 to second), lock))
        val reader = HukoriApplicationFocus(atm) { name -> if(name.endsWith(".ActivityTaskManagerService")) ModernAtm::class.java else type(name) }
        assertEquals("work.focused", reader.packageName(10, 3)); assertEquals("personal.focused", reader.packageName(0, 0))
        assertEquals("work.focused.MainActivity", reader.activity(10, 3)?.activityName)
        second.mFocusedApp = Record(10, Info("work.focused", "work.focused.SearchActivity"))
        assertEquals("work.focused.SearchActivity", reader.activity(10, 3)?.activityName)
        assertNull(reader.packageName(0, 3)); second.mFocusedApp = null; assertNull(reader.packageName(10, 3))
    }
    @Test fun aRemoteOrWrongReceiverCannotMasqueradeAsTheLocalService() {
        assertThrows(IllegalArgumentException::class.java) { HukoriApplicationFocus(Any(), ::type) }
    }
}
