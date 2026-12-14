package com.hewei.hukori.hook

import android.content.ClipData
import com.hewei.hukori.runtime.CapabilityUnavailable

/** Borrows one real ClipboardService commit monitor; never owns or closes system objects. */
internal class ClipboardCommitAccess(private val primary: (Any) -> ClipData?) : AutoCloseable {
    private class Target(val user: Int, val receiver: Any, val clipboard: Any, val monitor: Any)
    @Volatile private var target: Target? = null
    @Volatile private var closed = false

    /** Called only by the existing commit observer, while the platform still owns its lock. */
    fun observe(user: Int, receiver: Any, clipboard: Any, monitor: Any) {
        if (closed || !Thread.holdsLock(monitor)) return
        val current = target
        if (current?.user == user && current.receiver === receiver && current.clipboard === clipboard && current.monitor === monitor) return
        target = Target(user, receiver, clipboard, monitor)
        // Retirement may race the capture between its initial admission check and publication.
        if (closed) target = null
    }

    fun verifyMonitor(user: Int, receiver: Any, monitor: Any) {
        val current = target ?: throw CapabilityUnavailable("剪贴板原子回写尚无已验证的提交锁")
        if (closed || current.user != user || current.receiver !== receiver || current.monitor !== monitor)
            throw CapabilityUnavailable("剪贴板提交锁不匹配")
    }

    fun hasToken(user: Int, receiver: Any, expectedToken: String): Boolean {
        val current = target ?: throw CapabilityUnavailable("剪贴板原子回写尚无已验证的提交锁")
        if (current.user != user || current.receiver !== receiver || closed)
            throw CapabilityUnavailable("剪贴板提交来源已变化")
        return synchronized(current.monitor) {
            if (closed || target !== current) throw CapabilityUnavailable("剪贴板提交来源已变化")
            ClipboardHistoryCapture.token(primary(current.clipboard)) == expectedToken
        }
    }

    fun replace(user: Int, receiver: Any, expectedToken: String, write: () -> Unit): Boolean {
        require(expectedToken.isNotEmpty())
        val current = target ?: throw CapabilityUnavailable("剪贴板原子回写尚无已验证的提交锁")
        if (current.user != user || current.receiver !== receiver || closed)
            throw CapabilityUnavailable("剪贴板提交来源已变化")
        return synchronized(current.monitor) {
            if (closed || target !== current) throw CapabilityUnavailable("剪贴板提交来源已变化")
            if (ClipboardHistoryCapture.token(primary(current.clipboard)) != expectedToken) false
            else { write(); true }
        }
    }

    override fun close() { closed = true; target = null }
}
