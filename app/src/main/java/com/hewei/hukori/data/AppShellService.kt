package com.hewei.hukori.data

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Process
import com.hewei.hukori.runtime.ShellRpcEndpoint

class AppShellService : Service() {
    private val endpoint by lazy { ShellRpcEndpoint({ check(Binder.getCallingUid() == Process.SYSTEM_UID || Binder.getCallingUid() == Process.myUid()) }, 120000) }
    override fun onBind(intent: Intent) = endpoint
    override fun onDestroy() { endpoint.close(); super.onDestroy() }
}
