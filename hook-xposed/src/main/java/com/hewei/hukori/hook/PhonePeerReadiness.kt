package com.hewei.hukori.hook

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.model.Wire

/** Register before one initial lookup. Only actual runtime identity notifications reconnect. */
internal class PhonePeerReadiness(context: Context, handler: Handler, private val changed: () -> Unit) : AutoCloseable {
    private val resolver = context.contentResolver
    @Volatile private var active = false
    private var registered = false
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) { if(active)changed() }
    }
    /** The caller retains this owner before registration, including uncertain partial failures. */
    fun start() {
        check(!registered) { "phone_readiness_already_registered" }
        registered = true
        resolver.registerContentObserver(Uri.parse("content://${Wire.AUTHORITY}/${Protocol.PEER_READY_PATH}"), false, observer)
        active = true
        changed()
    }
    override fun close() {
        active = false
        if (registered) { resolver.unregisterContentObserver(observer); registered = false }
    }
}
