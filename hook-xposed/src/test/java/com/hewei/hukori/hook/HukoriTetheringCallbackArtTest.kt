package com.hewei.hukori.hook

import android.os.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Runs only in the reviewed owned ART runner; every Binder/Parcel/receiver belongs to this test. */
class HukoriTetheringCallbackArtTest {
    @Before fun requiresRealArt() { assumeTrue(System.getProperty("java.vm.name") == "Dalvik") }
    interface ResultApi : IInterface { fun onResult(value: Int) }
    class ResultStub { companion object { @JvmField val TRANSACTION_onResult = 1 } }
    class DuplicateStub { companion object {
        @JvmField val TRANSACTION_onCallbackStarted = 1
        @JvmField val TRANSACTION_onCallbackStopped = 1
        @JvmField val TRANSACTION_onConfigurationChanged = 3
        @JvmField val TRANSACTION_onTetherStatesChanged = 4
    } }
    class State(val value: Int) : Parcelable {
        override fun describeContents() = 0
        override fun writeToParcel(out: Parcel, flags: Int) { out.writeInt(value) }
        companion object { @JvmField val CREATOR: Parcelable.Creator<State> = object : Parcelable.Creator<State> {
            override fun createFromParcel(input: Parcel) = State(input.readInt())
            override fun newArray(size: Int): Array<State?> = arrayOfNulls(size)
        } }
    }
    interface EventApi : IInterface {
        fun onCallbackStarted(state: State?)
        fun onCallbackStopped(error: Int)
        fun onConfigurationChanged(state: State?)
        fun onTetherStatesChanged(state: State?)
    }
    class EventStub { companion object {
        @JvmField val TRANSACTION_onCallbackStarted = 1
        @JvmField val TRANSACTION_onCallbackStopped = 2
        @JvmField val TRANSACTION_onConfigurationChanged = 3
        @JvmField val TRANSACTION_onTetherStatesChanged = 4
    } }
    private fun type(name: String) = when(name) {
        ResultApi::class.java.name + "\$Stub" -> ResultStub::class.java
        EventApi::class.java.name + "\$Stub" -> EventStub::class.java
        "android.net.TetheringCallbackStartedParcel", "android.net.TetheringConfigurationParcel", "android.net.TetherStatesParcel" -> State::class.java
        else -> throw ClassNotFoundException(name)
    }
    private fun send(callback: HukoriTetheringCallback, descriptor: String, code: Int, write: (Parcel) -> Unit) {
        val parcel = Parcel.obtain()
        try {
            parcel.writeInterfaceToken(descriptor); write(parcel)
            assertTrue(callback.binder.transact(code, parcel, null, IBinder.FLAG_ONEWAY))
        } finally { parcel.recycle() }
    }
    @Test fun localAndParcelResultPathsAreEquivalentAndClosedRequestsCannotAffectLaterRequests() {
        val old = mutableListOf<Pair<String, Any?>>()
        val contract = HukoriTetheringCallback.Contract(ResultApi::class.java, ::type)
        val first = HukoriTetheringCallback(contract) { name, value -> old += name to value }
        (first.proxy as ResultApi).onResult(0)
        send(first, contract.descriptor, 1) { it.writeInt(7) }
        assertEquals(listOf("onResult" to 0, "onResult" to 7), old)
        first.close()
        val fresh = mutableListOf<Any?>()
        val second = HukoriTetheringCallback(contract) { _, value -> fresh += value }
        try {
            (first.proxy as ResultApi).onResult(9)
            send(first, contract.descriptor, 1) { it.writeInt(11) }
            (second.proxy as ResultApi).onResult(0)
            assertEquals(2, old.size); assertEquals(listOf(0), fresh)
        } finally { second.close() }
    }
    @Test fun parcelCreatorsNullPayloadsBoundsAndDuplicateTransactionsAreChecked() {
        val seen = mutableListOf<Pair<String, Any?>>()
        val callback = HukoriTetheringCallback(EventApi::class.java, ::type) { name, value -> seen += name to value }
        try {
            send(callback, EventApi::class.java.name, 1) { it.writeInt(1); State(42).writeToParcel(it, 0) }
            send(callback, EventApi::class.java.name, 4) { it.writeInt(0) }
            assertEquals(42, (seen[0].second as State).value)
            assertEquals("onTetherStatesChanged" to null, seen[1])
            send(callback, EventApi::class.java.name, 4) { it.writeByteArray(ByteArray(262145)) }
            assertEquals("failure", seen.last().first)
        } finally { callback.close() }
        assertThrows(IllegalArgumentException::class.java) {
            HukoriTetheringCallback.Contract(EventApi::class.java) { if(it.endsWith("\$Stub")) DuplicateStub::class.java else type(it) }
        }
    }
}
