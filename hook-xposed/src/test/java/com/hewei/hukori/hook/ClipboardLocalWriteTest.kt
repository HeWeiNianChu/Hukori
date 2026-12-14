package com.hewei.hukori.hook

import android.content.ClipData
import android.os.Handler
import android.os.Looper
import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ClipboardLocalWriteTest {
    private class ClearHandler : Handler(Looper.getMainLooper()) {
        companion object { const val MSG_CLEAR = 101 }
    }
    private class Binder(val lock: Any, private val mClipboardClearHandler: Handler = ClearHandler()) {
        var scheduled: List<Int>? = null
        @Suppress("unused") private fun scheduleAutoClear(user: Int, uid: Int, device: Int) {
            assertTrue(Thread.holdsLock(lock))
            scheduled = listOf(user, uid, device)
        }
    }
    private class Service {
        val lock = Any()
        var allowed = true
        var selectedDevice = 0
        var committed: ClipData? = null
        var writes = 0
        var checkedOwner = false
        @Suppress("unused") private fun getIntendingUid(pkg: String, user: Int): Int {
            assertFalse(Thread.holdsLock(lock))
            assertEquals("android", pkg)
            return user * 100000 + 1000
        }
        @Suppress("unused") private fun getIntendingDeviceId(device: Int, uid: Int): Int {
            assertFalse(Thread.holdsLock(lock))
            assertEquals(0, device)
            assertEquals(1001000, uid)
            return selectedDevice
        }
        @Suppress("unused") private fun clipboardAccessAllowed(op: Int, pkg: String, attribution: String?, uid: Int, user: Int, device: Int): Boolean {
            assertFalse(Thread.holdsLock(lock))
            assertEquals(listOf("android", null, 1001000, 10, selectedDevice), listOf(pkg, attribution, uid, user, device))
            return allowed
        }
        @Suppress("unused") private fun checkDataOwner(clip: ClipData, uid: Int) {
            assertFalse(Thread.holdsLock(lock))
            assertEquals(1001000, uid)
            checkedOwner = true
        }
        @Suppress("unused") private fun setPrimaryClipInternalLocked(clip: ClipData?, uid: Int, device: Int, pkg: String) {
            assertTrue(Thread.holdsLock(lock))
            assertEquals(listOf(1001000, 0, "android"), listOf(uid, device, pkg))
            committed = clip
            writes++
        }
    }

    @Test fun platformPermissionAndUriChecksPrecedeTheAtomicCommitAndAutoClearIsPreserved() {
        val service = Service()
        val binder = Binder(service.lock)
        val calls = ClipboardLocalWrite(service, binder, "android", 10)
        val clip = ClipData.newPlainText("", "replacement")
        assertEquals(0, service.writes)
        val write = calls.prepare(clip)
        assertTrue(service.checkedOwner)
        assertNull(binder.scheduled)
        synchronized(service.lock) { write() }
        assertSame(clip, service.committed)
        assertEquals(listOf(10, 1001000, 0), binder.scheduled)
        val clear = calls.prepare(null)
        synchronized(service.lock) { clear() }
        assertNull(service.committed)
        assertEquals(2, service.writes)
    }

    @Test fun editingDoesNotRequireAnAutoClearConstantThatThePlatformInlined() {
        val service = Service()
        val binder = Binder(service.lock, Handler(Looper.getMainLooper()))
        val calls = ClipboardLocalWrite(service, binder, "android", 10)
        val clip = ClipData.newPlainText("", "edited")
        val write = calls.prepare(clip)
        synchronized(service.lock) { write() }
        assertSame(clip, service.committed)
        assertEquals(listOf(10, 1001000, 0), binder.scheduled)
        assertThrows(CapabilityUnavailable::class.java) { calls.prepare(null) }
        assertEquals(1, service.writes)
    }

    @Suppress("unused")
    private class SeparateUserService {
        val lock = Any()
        var selectedUser = 10
        var authorized = false
        var ownerChecked = false
        var committed: ClipData? = null
        private fun getCallingUidFlagged(pkg: String, user: Int): Int {
            assertFalse(Thread.holdsLock(lock))
            assertEquals("android", pkg)
            assertEquals(10, user)
            return 1000
        }
        private fun getIntendingUserId(pkg: String, user: Int) = selectedUser
        private fun getIntendingDeviceId(device: Int, uid: Int): Int {
            assertEquals(1000, uid)
            return device
        }
        private fun clipboardAccessAllowed(op: Int, pkg: String, attribution: String?, uid: Int, user: Int, device: Int): Boolean {
            assertFalse(Thread.holdsLock(lock))
            assertEquals(listOf("android", null, 1000, 10, 0), listOf(pkg, attribution, uid, user, device))
            authorized = true
            return true
        }
        private fun checkDataOwner(clip: ClipData, uid: Int) {
            assertTrue(authorized)
            assertFalse(Thread.holdsLock(lock))
            assertEquals(1000, uid)
            ownerChecked = true
        }
        private fun setPrimaryClipInternalLocked(clip: ClipData, uid: Int, user: Int, device: Int, pkg: String) {
            assertTrue(Thread.holdsLock(lock))
            assertTrue(ownerChecked)
            assertEquals(listOf(1000, 10, 0, "android"), listOf(uid, user, device, pkg))
            committed = clip
        }
    }

    @Test fun separateCallerAndUserFollowTheValidatedTargetThroughPermissionScheduleAndCommit() {
        val service = SeparateUserService()
        val binder = Binder(service.lock)
        val calls = ClipboardLocalWrite(service, binder, "android", 10)
        val clip = ClipData.newPlainText("", "sample")
        service.selectedUser = 11
        assertThrows(IllegalStateException::class.java) { calls.prepare(clip) }
        assertFalse(service.authorized)
        assertNull(binder.scheduled)
        service.selectedUser = 10
        val write = calls.prepare(clip)
        assertTrue(service.ownerChecked)
        assertNull(service.committed)
        synchronized(service.lock) { write() }
        assertSame(clip, service.committed)
        assertEquals(listOf(10, 1000, 0), binder.scheduled)
    }

    private class UserScopedService {
        val lock = Any()
        var written: ClipData? = null
        var permissionChecked = false
        @Suppress("unused") private fun getIntendingUid(pkg: String, user: Int) = user * 100000 + 1000
        @Suppress("unused") private fun clipboardAccessAllowed(op: Int, pkg: String, uid: Int, user: Int): Boolean {
            assertFalse(Thread.holdsLock(lock))
            permissionChecked = true
            return true
        }
        @Suppress("unused") private fun checkDataOwner(clip: ClipData, uid: Int) {
            assertFalse(Thread.holdsLock(lock))
        }
        @Suppress("unused") private fun setPrimaryClipInternalLocked(clip: ClipData?, uid: Int, pkg: String) {
            assertTrue(Thread.holdsLock(lock))
            written = clip
        }
    }

    @Test fun userScopedLayoutWithoutAutoClearKeepsItsOriginalContract() {
        val service = UserScopedService()
        val calls = ClipboardLocalWrite(service, Any(), "android", 10)
        val clip = ClipData.newPlainText("", "value")
        val write = calls.prepare(clip)
        assertTrue(service.permissionChecked)
        assertNull(service.written)
        synchronized(service.lock) { write() }
        assertSame(clip, service.written)
    }

    @Test fun deniedOrUnexpectedDeviceNeverGetsACommitClosure() {
        val service = Service()
        val calls = ClipboardLocalWrite(service, Binder(service.lock), "android", 10)
        service.allowed = false
        assertThrows(CapabilityUnavailable::class.java) { calls.prepare(null) }
        service.allowed = true
        service.selectedDevice = 7
        assertThrows(IllegalStateException::class.java) { calls.prepare(null) }
        assertEquals(0, service.writes)
    }
}
