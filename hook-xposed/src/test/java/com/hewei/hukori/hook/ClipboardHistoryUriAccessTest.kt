package com.hewei.hukori.hook

import android.os.Binder
import android.os.IBinder
import android.os.Process
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ClipboardHistoryUriAccessTest {
    @Test fun sourceUserIsExplicitAndEmbeddedUserIsNotDuplicated() {
        val local = ClipboardHistoryUriAccess.source("content://photo.provider/a%2Fb", 10)
        assertEquals(10, local.user)
        assertEquals("content://photo.provider/a%2Fb", local.uri.toString())
        assertEquals("content://10@photo.provider/a%2Fb", local.qualified.toString())
        val shared = ClipboardHistoryUriAccess.source("content://11@photo.provider/a%2Fb", 10)
        assertEquals(11, shared.user)
        assertEquals("content://photo.provider/a%2Fb", shared.uri.toString())
        assertEquals("content://11@photo.provider/a%2Fb", shared.qualified.toString())
    }

    @Test fun malformedUsersAndNonContentUrisAreRejected() {
        listOf("file:///tmp/a", "content://bad@provider/a", "content://-1@provider/a", "content://10@/a",
            "content://10@11@provider/a", "content://10%40provider/a").forEach {
            assertThrows(IllegalArgumentException::class.java) { ClipboardHistoryUriAccess.source(it, 0) }
        }
    }

    private class Grants : ClipboardHistoryUriAccess.Grants {
        override var valid = true
        val owners = LinkedHashSet<IBinder>()
        val revoked = ArrayList<IBinder>()
        var revokeFailure: Throwable? = null
        var grantFailure: Throwable? = null
        var source: ClipboardHistoryUriAccess.Source? = null
        var sourceUid = -1
        var targetUser = -1
        var targetPackage = ""
        var closes = 0
        override fun create() = Binder().also(owners::add)
        override fun grant(owner: IBinder, sourceUid: Int, targetPackage: String,
            source: ClipboardHistoryUriAccess.Source, targetUser: Int) {
            assertTrue(owner in owners)
            this.source = source
            this.sourceUid = sourceUid
            this.targetPackage = targetPackage
            this.targetUser = targetUser
            grantFailure?.let { throw it }
        }
        override fun revoke(owner: IBinder) {
            revoked += owner
            revokeFailure?.let { throw it }
            assertTrue(owners.remove(owner))
        }
        override fun close() { assertTrue(owners.isEmpty()); closes++ }
    }

    @Test fun importUsesWriterUserAndAlwaysRevokesItsOwnGrant() {
        val grants = Grants()
        val access = ClipboardHistoryUriAccess(grants, "android")
        val value = access.read("content://provider/image", 1012345) { uri ->
            assertEquals(1, grants.owners.size)
            assertEquals("content://10@provider/image", uri.toString())
            "imported"
        }
        assertEquals("imported", value)
        assertEquals(1012345, grants.sourceUid)
        assertEquals(10, grants.source!!.user)
        assertEquals("content://provider/image", grants.source!!.uri.toString())
        assertEquals(Process.myUid() / 100000, grants.targetUser)
        assertEquals("android", grants.targetPackage)
        assertTrue(grants.owners.isEmpty())
        access.close()
        assertEquals(1, grants.closes)
    }

    @Test fun failedImportRetainsFailedCleanupUntilExplicitCloseRetry() {
        val grants = Grants()
        val access = ClipboardHistoryUriAccess(grants, "android")
        val readFailure = IllegalStateException("provider disappeared")
        val cleanupFailure = IllegalStateException("revoke failed")
        grants.revokeFailure = cleanupFailure
        val thrown = assertThrows(IllegalStateException::class.java) {
            access.read("content://11@provider/image", 1012345) { throw readFailure }
        }
        assertSame(readFailure, thrown)
        assertSame(cleanupFailure, thrown.suppressed.single())
        assertEquals(1, grants.owners.size)
        assertThrows(IllegalStateException::class.java) { access.close() }
        assertFalse(access.valid)
        assertEquals(0, grants.closes)
        grants.revokeFailure = null
        access.close()
        assertTrue(grants.owners.isEmpty())
        assertEquals(1, grants.closes)
        assertEquals(1, grants.revoked.distinct().size)
        assertEquals(11, grants.source!!.user)
    }

    @Test fun failedGrantNeverOpensProviderAndReleasesOwner() {
        val grants = Grants().apply { grantFailure = SecurityException("denied") }
        val access = ClipboardHistoryUriAccess(grants, "android")
        assertThrows(SecurityException::class.java) {
            access.read("content://provider/image", 12345) { fail("must not read without grant") }
        }
        assertTrue(grants.owners.isEmpty())
        access.close()
    }

    @Test fun unresolvedGrantsHaveABoundAndInvalidServiceDoesNotCreateOwners() {
        val grants = Grants().apply { revokeFailure = IllegalStateException("revoke failed") }
        val access = ClipboardHistoryUriAccess(grants, "android")
        repeat(128) {
            assertThrows(IllegalStateException::class.java) {
                access.read("content://provider/image", 12345) { Unit }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            access.read("content://provider/image", 12345) { fail("over budget") }
        }
        assertEquals(128, grants.owners.size)
        grants.revokeFailure = null
        grants.valid = false
        assertThrows(IllegalStateException::class.java) {
            access.read("content://provider/image", 12345) { fail("invalid service") }
        }
        access.close()
        assertTrue(grants.owners.isEmpty())
    }
}
