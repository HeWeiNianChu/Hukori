package com.hewei.hukori.ipc

import android.os.Binder

/**
 * Authenticate a private dialog Binder endpoint using its already established peer UID.
 * The host is shared only with the authenticated backend; each result endpoint is shared
 * only with the authenticated host. Request IDs, host generations and revocation still apply.
 * Oneway Binder calls have no reliable caller PID, and cross-process /proc is not readable
 * from every SystemUI sandbox. Never derive dialog authority from either of those sources.
 */
object DialogCaller {
    fun enforceUid(expectedUid: Int) {
        if (expectedUid < 0 || Binder.getCallingUid() != expectedUid) {
            throw SecurityException("对话框调用方身份不匹配")
        }
    }
}
