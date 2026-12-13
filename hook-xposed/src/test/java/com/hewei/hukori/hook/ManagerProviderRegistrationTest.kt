package com.hewei.hukori.hook

import android.content.ContentProvider
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.model.Wire
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, shadows = [RecordingRegistrationResolver::class])
class ManagerProviderRegistrationTest {
    private val runtime = Binder(); private val store = Binder()
    private val resolver get() = RuntimeEnvironment.getApplication().contentResolver
    private val provider = OwnedRegistrationProvider()

    @Before fun setup() {
        RecordingRegistrationResolver.clients.clear()
        ShadowContentResolver.registerProviderInternal(Wire.AUTHORITY, provider)
    }
    private fun assertReleased(count: Int) {
        assertEquals(count, RecordingRegistrationResolver.clients.size)
        assertTrue(RecordingRegistrationResolver.clients.all { Shadows.shadowOf(it).isReleased })
    }

    @Test fun successfulRegistrationRetainsBinderIdentityAndClosesClient() {
        ManagerProviderRegistration.register(resolver, runtime, store)
        assertEquals(1, provider.calls)
        assertEquals(Protocol.REGISTER, provider.method)
        assertSame(runtime, provider.extras!!.getBinder(Protocol.BINDER))
        assertSame(store, provider.extras!!.getBinder(Protocol.STORE_BINDER))
        assertReleased(1)
    }
    @Test fun nullReplyIsAnUnacknowledgedRegistrationWithoutRetry() {
        provider.reply = { null }
        val error = assertThrows(IllegalStateException::class.java) { ManagerProviderRegistration.register(resolver, runtime, store) }
        assertEquals("manager_registration_not_acknowledged", error.message)
        assertEquals(1, provider.calls); assertReleased(1)
    }
    @Test fun aDeadProviderAllowsExactlyOneImmediateReacquire() {
        provider.reply = { if (provider.calls == 1) throw DeadObjectException() else Bundle() }
        ManagerProviderRegistration.register(resolver, runtime, store)
        assertEquals(2, provider.calls); assertReleased(2)
    }
    @Test fun repeatedProviderDeathIsReturnedAndNotRetriedAgain() {
        provider.reply = { throw DeadObjectException() }
        assertThrows(DeadObjectException::class.java) { ManagerProviderRegistration.register(resolver, runtime, store) }
        assertEquals(2, provider.calls); assertReleased(2)
    }
    @Test fun applicationFailureNeverRetriesOrLeavesTheClientOpen() {
        provider.reply = { throw SecurityException("Owned refusal") }
        assertThrows(SecurityException::class.java) { ManagerProviderRegistration.register(resolver, runtime, store) }
        assertEquals(1, provider.calls); assertReleased(1)
    }
}

@Implements(ContentResolver::class)
class RecordingRegistrationResolver : ShadowContentResolver() {
    companion object { val clients = ArrayList<ContentProviderClient>() }
    @Implementation
    override fun acquireUnstableContentProviderClient(name: String): ContentProviderClient? =
        super.acquireUnstableContentProviderClient(name)?.also { clients.add(it) }
}

class OwnedRegistrationProvider : ContentProvider() {
    var calls = 0; var method: String? = null; var extras: Bundle? = null
    var reply: () -> Bundle? = { Bundle() }
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        calls++; this.method = method; this.extras = extras; return reply()
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("No owned data writes")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = error("No owned data writes")
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("No owned data writes")
}
