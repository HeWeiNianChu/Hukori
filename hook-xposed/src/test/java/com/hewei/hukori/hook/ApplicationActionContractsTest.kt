package com.hewei.hukori.hook

import android.os.IInterface
import android.os.IBinder
import android.os.Parcel
import android.os.UserHandle
import android.view.inputmethod.InputMethodInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class ApplicationActionContractsTest {
    class IntegerInput {
        var user = -1
        fun getEnabledInputMethodList(): List<InputMethodInfo> = error("process-user wrapper must not be called")
        fun getEnabledInputMethodListAsUser(value: Int): List<InputMethodInfo> { user = value; return emptyList() }
    }
    class HandleInput {
        var user: UserHandle? = null
        fun getEnabledInputMethodListAsUser(value: UserHandle): List<InputMethodInfo> { user = value; return emptyList() }
    }
    class BrokenInput { fun getEnabledInputMethodListAsUser(value: Int): String = value.toString() }
    open class Parent { @JvmField var count = 4; fun result(value: Int): Int = value }
    class Child : Parent()
    class Wrong { companion object { @JvmStatic fun result(value: Int): Int = value; @JvmField var count = 0 } }

    @Test fun explicitUserSelectionHandlesWrapperSignatureMigrationWithoutCurrentProcessFallback() {
        val integer = IntegerInput(); val handle = HandleInput()
        assertTrue(ApplicationInputMethods(integer).enabled(10).isEmpty()); assertEquals(10, integer.user)
        assertTrue(ApplicationInputMethods(handle).enabled(12).isEmpty())
        assertEquals(UserHandle.getUserHandleForUid(1_200_000), handle.user)
        assertThrows(IllegalStateException::class.java) { ApplicationInputMethods(BrokenInput()) }
    }
    @Test fun exactMembersPermitInheritanceButRejectWrongTypesAndStaticOwnership() {
        assertEquals(4, ApplicationMembers.field(Child::class.java, "count") { it == Integer.TYPE }.getInt(Child()))
        assertEquals(9, ApplicationMembers.call(ApplicationMembers.method(Child::class.java, "result", Integer.TYPE, Integer.TYPE), Child(), 9))
        assertThrows(IllegalStateException::class.java) { ApplicationMembers.method(Child::class.java, "result", Void.TYPE, Integer.TYPE) }
        assertThrows(IllegalStateException::class.java) { ApplicationMembers.method(Wrong::class.java, "result", Integer.TYPE, Integer.TYPE) }
        assertThrows(IllegalStateException::class.java) { ApplicationMembers.field(Wrong::class.java, "count") { it == Integer.TYPE } }
    }
    private fun contract(): PackageDataCallback.Contract {
        val access = SystemControlAccess(javaClass.classLoader!!)
        return PackageDataCallback.Contract(access, access.type("android.content.pm.IPackageDataObserver"))
    }
    private fun local(callback: PackageDataCallback, contract: PackageDataCallback.Contract, pkg: String, success: Boolean) {
        ApplicationMembers.call(ApplicationMembers.method(contract.type, "onRemoveCompleted", Void.TYPE, String::class.java, java.lang.Boolean.TYPE), callback.api, pkg, success)
    }
    @Test fun callbackRejectsWrongPackageAndAcceptsExactlyOneActualResult() {
        val contract = contract(); val callback = PackageDataCallback(contract, "app.target")
        local(callback, contract, "app.other", true); assertFalse(callback.future.isDone)
        local(callback, contract, "app.target", false); local(callback, contract, "app.target", true)
        assertFalse(callback.future.join()); callback.close()
    }
    @Test fun binderCallbackUsesExactTransactionAndCancellationDetachesLateResults() {
        val contract = contract(); val callback = PackageDataCallback(contract, "app.target")
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(contract.type.name); data.writeString("app.target"); data.writeInt(1)
            assertTrue((callback.api as IInterface).asBinder().transact(contract.transaction, data, null, IBinder.FLAG_ONEWAY))
            assertTrue(callback.future.join())
        } finally { data.recycle(); callback.close() }
        val cancelled = PackageDataCallback(contract, "app.target"); cancelled.close()
        local(cancelled, contract, "app.target", true); assertFalse(cancelled.future.isDone)
    }
}
