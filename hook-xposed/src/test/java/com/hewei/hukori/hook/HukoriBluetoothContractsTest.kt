@file:Suppress("UNUSED_PARAMETER")
package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.time.Duration

class HukoriBluetoothContractsTest {
    class Device
    class Source
    class Old {fun getBondedDevices()=arrayOf(Device());fun getConnectionState(device:Device)=1}
    class ArraySource {fun getBondedDevices(source:Source)=arrayOf(Device());fun getConnectionStateWithAttribution(device:Device,source:Source)=1}
    class ListSource {fun getBondedDevices(source:Source)=listOf(Device());fun getConnectionState(device:Device,source:Source)=1}
    class Receiver {
        companion object {@JvmStatic fun get()=Receiver()}
        class Result {fun getValue(value:Any?):Any?=value}
        fun awaitResultNoInterrupt(timeout:Duration)=Result()
    }
    class Async {fun getBondedDevices(source:Source,receiver:Receiver) {};fun getConnectionStateWithAttribution(device:Device,source:Source,receiver:Receiver) {}}
    class Mixed {fun getBondedDevices(source:Source)=listOf(Device());fun getConnectionStateWithAttribution(device:Device,source:Source,receiver:Receiver) {}}
    private fun types(shaded:Boolean=true):(String)->Class<*> = {name->when(name) {
        "android.content.AttributionSource"->Source::class.java
        (if(shaded)"com.android.bluetooth.x." else "")+"com.android.modules.utils.SynchronousResultReceiver"->Receiver::class.java
        (if(shaded)"com.android.bluetooth.x." else "")+"com.android.modules.utils.SynchronousResultReceiver\$Result"->Receiver.Result::class.java
        else->throw ClassNotFoundException(name)
    } }
    @Test fun selectsWholeLegacyArrayListAndBothReceiverFamiliesWithoutSdkRange() {
        val old=HukoriBluetoothContracts.select(Old::class.java,Device::class.java) {throw ClassNotFoundException(it)}
        assertFalse(old.attribution);assertNull(old.receiver)
        for(owner in listOf(ArraySource::class.java,ListSource::class.java)) {
            val route=HukoriBluetoothContracts.select(owner,Device::class.java,types())
            assertTrue(route.attribution);assertNull(route.receiver);assertEquals(owner,route.connected.declaringClass)
        }
        for(shaded in listOf(false,true)) {
            val route=HukoriBluetoothContracts.select(Async::class.java,Device::class.java,types(shaded))
            assertNotNull(route.receiver);assertNotNull(route.await);assertNotNull(route.value)
        }
    }
    @Test fun mixedIncompleteFamiliesAndWrongReceiverIdentityAreRejected() {
        assertThrows(NoSuchMethodException::class.java) {HukoriBluetoothContracts.select(Mixed::class.java,Device::class.java,types())}
        assertThrows(NoSuchMethodException::class.java) {HukoriBluetoothContracts.select(Async::class.java,Device::class.java) {name->if(name=="android.content.AttributionSource")Source::class.java else throw ClassNotFoundException(name)}}
    }
}
