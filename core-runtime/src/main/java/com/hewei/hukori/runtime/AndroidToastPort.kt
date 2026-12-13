package com.hewei.hukori.runtime

import android.content.Context
import android.net.Uri
import android.os.*
import android.widget.Toast
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.model.*

/** Shows system-owned Toasts locally, and app-owned Toasts only through the authenticated provider. */
class AndroidToastPort(private val context: Context, private val host: RuntimeHost, private val user: () -> Int) : ToastPort {
    private val contexts=HukoriUserContext(context)
    private val systemToast=HukoriSystemToast()
    override fun show(value: ToastConfiguration, token: RunToken): String {
        token.check(); host.checkScope(token.executionScope)
        val selected = user()
        if(value.source == "SYSTEM") {
            if(Process.myUid() != Process.SYSTEM_UID) throw CapabilityUnavailable("系统吐司需要系统运行环境")
            host.onThread(ScriptThread.UI,token) {
                token.check(); host.checkScope(token.executionScope)
                check(selected == user()) { "用户已切换" }
                systemToast.show(contexts.forUser(selected),value.message,duration(value.duration)) {
                    token.check();host.checkScope(token.executionScope);check(selected==user()) {"用户已切换"}
                }
            }
        } else if(Process.myUid() != Process.SYSTEM_UID) {
            host.onThread(ScriptThread.UI,token) { token.check(); Toast.makeText(context,value.message,duration(value.duration)).show() }
        } else {
            // The app checks this token immediately before showing, even if its main queue was delayed.
            val gate = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if(code != Protocol.TOAST_CHECK) return super.onTransact(code,data,reply,flags)
                    reply?.writeNoException()
                    reply?.writeInt(if(runCatching { token.check();host.checkScope(token.executionScope);check(selected == user()) }.isSuccess) 1 else 0)
                    return true
                }
            }
            val response = contexts.forUser(selected).contentResolver.call(Uri.parse("content://${Wire.AUTHORITY}"),Protocol.SHOW_TOAST,null,Bundle().apply {
                putString("message",value.message);putString("duration",value.duration);putInt("userId",selected)
                putLong("expiresAt",SystemClock.elapsedRealtime() + 5000);putBinder("gate",gate)
            }) ?: throw CapabilityUnavailable("应弦吐司桥接未响应")
            check(response.getString("status") == "SUBMITTED") { response.getString("error") ?: "应弦吐司提交失败" }
        }
        return "SUBMITTED"
    }
    companion object {
        fun duration(value: String) = when(value) { "SHORT" -> Toast.LENGTH_SHORT; "LONG" -> Toast.LENGTH_LONG; else -> error("吐司时长无效") }
    }
}
