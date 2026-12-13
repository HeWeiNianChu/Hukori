package com.hewei.hukori.data

import android.content.Context
import android.os.*
import android.widget.Toast
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.runtime.AndroidToastPort
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Called only after BridgeProvider authenticates SYSTEM_UID. Never changes toast attribution. */
internal object AppToastBridge {
    fun show(context: Context, request: Bundle): Bundle {
        require(request.getInt("userId",-1) == Process.myUid() / 100000) { "吐司用户不匹配" }
        val message = requireNotNull(request.getString("message"))
        require(message.isNotBlank() && message.length <= 32768)
        val duration = AndroidToastPort.duration(requireNotNull(request.getString("duration")))
        val expiry = request.getLong("expiresAt")
        require(expiry > SystemClock.elapsedRealtime() && expiry - SystemClock.elapsedRealtime() <= 5000)
        val gate = requireNotNull(request.getBinder("gate"))
        val main = Handler(Looper.getMainLooper())
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        val task = FutureTask {
            check(SystemClock.elapsedRealtime() < expiry) { "吐司请求已过期" }
            val input = Parcel.obtain();val output = Parcel.obtain()
            try {
                check(gate.transact(Protocol.TOAST_CHECK,input,output,0)) { "吐司请求状态不可用" }
                output.readException();check(output.readInt() == 1) { "吐司请求已取消" }
            } finally { input.recycle();output.recycle() }
            check(!cancelled.get() && SystemClock.elapsedRealtime() < expiry) { "吐司请求已取消或过期" }
            Toast.makeText(context.applicationContext,message,duration).show()
            "SUBMITTED"
        }
        if(Looper.myLooper() == Looper.getMainLooper()) task.run() else check(main.post(task))
        return try { Bundle().apply { putString("status",task.get(3,TimeUnit.SECONDS)) } }
        catch(e: Exception) {
            cancelled.set(true);task.cancel(false);main.removeCallbacks(task)
            Bundle().apply { putString("status","FAILED");putString("error",(e.cause?.message ?: e.message ?: "吐司提交失败").take(512)) }
        }
    }
}
