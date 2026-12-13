package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.invoke.MethodHandle

/** Avoid KeyguardManager's false-on-RemoteException result and process-user legacy wrapper. */
internal object ClipboardUserAccess {
    fun locked(target: HukoriCallTarget, user: Int): MethodHandle {
        target.optional("isDeviceLocked", java.lang.Boolean.TYPE, Integer.TYPE, Integer.TYPE)?.let { return SystemControlAccess.fixed(it, 0, user, 0) }
        target.optional("isDeviceLocked", java.lang.Boolean.TYPE, Integer.TYPE)?.let { return SystemControlAccess.fixed(it, 0, user) }
        throw CapabilityUnavailable("无法确认此用户的剪贴板锁定状态")
    }
}
