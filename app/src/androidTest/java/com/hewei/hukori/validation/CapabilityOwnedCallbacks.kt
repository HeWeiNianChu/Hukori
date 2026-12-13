package com.hewei.hukori.validation

import android.os.Bundle
import android.os.Parcel
import android.os.ResultReceiver
import java.util.concurrent.CountDownLatch

/** Send only a framework Parcelable class across the owned provider boundary. */
internal object CapabilityOwnedCallbacks {
    fun entered(latch: CountDownLatch): ResultReceiver {
        val local = object : ResultReceiver(null) {
            override fun onReceiveResult(code: Int, data: Bundle?) {
                if (code == 1) latch.countDown()
            }
        }
        val parcel = Parcel.obtain()
        return try {
            // writeToParcel carries the callback Binder, without the anonymous Kotlin class.
            local.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            ResultReceiver.CREATOR.createFromParcel(parcel).also {
                check(it.javaClass == ResultReceiver::class.java)
            }
        } finally { parcel.recycle() }
    }
}
