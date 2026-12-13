package com.hewei.hukori.ipc

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import java.io.File

/** Test APK only. A real remote caller; never connects to the production runtime. */
open class PeerFixtureClientService : Service() {
    private val lifetime = Binder()
    @Volatile private var peer: IHukoriHookPeer? = null

    override fun onCreate() {
        super.onCreate()
        Thread.setDefaultUncaughtExceptionHandler { _, failure ->
            runCatching { File(filesDir, "peer-worker-failure.txt").writeText(android.util.Log.getStackTraceString(failure)) }
            Process.killProcess(Process.myPid())
        }
    }

    override fun onBind(intent: Intent): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(PeerIpcInstrumentation.CONTROL)
            val command = requireNotNull(data.readString())
            val args = data.readBundle(javaClass.classLoader) ?: Bundle()
            val result = Bundle().apply { putInt("uid", Process.myUid()); putInt("pid", Process.myPid()) }
            try {
                when (command) {
                    "connect" -> {
                        val input = Parcel.obtain(); val output = Parcel.obtain()
                        try {
                            input.writeInterfaceToken(PeerIpcInstrumentation.CONTROL)
                            input.writeStrongBinder(lifetime)
                            check(requireNotNull(args.getBinder("bootstrap")).transact(FIRST_CALL_TRANSACTION, input, output, 0))
                            output.readException()
                            val binder = requireNotNull(output.readStrongBinder())
                            peer = IHukoriHookPeer.Stub.asInterface(binder)
                            result.putBinder("peer", binder)
                        } finally { input.recycle(); output.recycle() }
                    }
                    "adopt" -> peer = IHukoriHookPeer.Stub.asInterface(args.getBinder("peer"))
                    "plan" -> result.putByteArray("plan", requireNotNull(peer).getPlan(requireNotNull(args.getByteArray("request"))))
                    "report" -> requireNotNull(peer).reportErrors(args.getStringArray("ids"), args.getStringArray("messages"))
                    "submit" -> requireNotNull(peer).submit(args.getByteArray("events"))
                    "screen" -> requireNotNull(peer).screenChanged(1, 23, "owned-node", "owned-text")
                    "protocol" -> result.putInt("protocol", requireNotNull(peer).protocolVersion)
                    "protocolAsOneway" -> {
                        val input = Parcel.obtain()
                        try {
                            input.writeInterfaceToken("com.hewei.hukori.ipc.IHukoriHookPeer")
                            check(requireNotNull(peer).asBinder().transact(5, input, null, FLAG_ONEWAY))
                        } finally { input.recycle() }
                    }
                    "close" -> requireNotNull(peer).close()
                    else -> error("unknown fixture command")
                }
            } catch (failure: Throwable) {
                result.putString("error", failure.toString())
            }
            requireNotNull(reply).writeNoException()
            reply.writeBundle(result)
            return true
        }
    }

    override fun onDestroy() {
        runCatching { peer?.close() }
        peer = null
        super.onDestroy()
    }
}

class ForeignPeerFixtureClientService : PeerFixtureClientService()
