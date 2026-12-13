package com.android.systemui.qs.tileimpl

import android.os.Handler
import android.os.Looper

/** Task-owned executable queue fixture, not Android or ROM source. */
class QSTileImpl(val mHandler: Handler, val mUiHandler: Handler) {
    val mListeners = mutableSetOf<Any>()
    var source = 1
    var state = 0
    var refreshes = 0
    var clicks = 0
    var acquireFailure = false
    var refreshFailure = false
    var releaseFailureAfterRemoval = false
    val events = mutableListOf<String>()
    fun handleSetListeningInternal(token: Any, listening: Boolean) {
        check(Looper.myLooper() === mHandler.looper)
        events += if (listening) "acquire" else "release"
        if (listening) {
            mListeners += token
            if (acquireFailure) error("partial registration")
            mUiHandler.post {
                events += "resumed"
                mHandler.post { handleRefreshState(null) }
            }
        } else {
            if (mListeners.remove(token) && releaseFailureAfterRemoval) error("partial removal")
            mUiHandler.post { events += "stopped" }
        }
    }
    fun handleRefreshState(unused: Any?) {
        check(Looper.myLooper() === mHandler.looper)
        if (refreshFailure) error("refresh failed")
        refreshes++; state = source; events += "refresh"
    }
    fun click() {
        check(Looper.myLooper() === mUiHandler.looper)
        events += "wrapper"
        mHandler.post {
            check(mListeners.isNotEmpty())
            clicks++; events += "handled"
        }
    }
}
