package com.hewei.hukori.hook

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*

/** All mutable state lives on AUDIO_FOCUS; the platform callback only enqueues a bounded event. */
internal class ApplicationAudioFocus(private val context: Context, private val user: Int,
    private val dispatch: (Any, () -> Unit) -> Unit, private val currentCommand: (String) -> RuleDefinition?) : AutoCloseable {
    private val manager by lazy { requireNotNull(context.getSystemService(AudioManager::class.java)) { "音频服务未就绪" } }
    private val pending = LinkedHashSet<AudioFocusRequest>()
    // Only retained while owners.request synchronously acquires on AUDIO_FOCUS.
    private var acquiringToken: RunToken? = null
    private val owners = AudioFocusOwners { loss ->
        // Previous failed acquisition/abandon keeps its handle here for explicit recovery.
        cleanPending()
        val lossKey = Any()
        val lossSent = java.util.concurrent.atomic.AtomicBoolean()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ change -> if(change == AudioManager.AUDIOFOCUS_LOSS && lossSent.compareAndSet(false, true)) {
                // Never propagate a delivery error into system_server's main Looper.
                try { dispatch(lossKey) { changing(loss) } }
                catch(t: Throwable) { android.util.Log.e("HukoriAudioFocus", "Focus loss delivery failed; owner retained", t) }
            } }, Handler(Looper.getMainLooper()))
            .build()
        val audioManager = manager
        // Service lookup and cleanup may block; recheck at the actual submission boundary.
        checkNotNull(acquiringToken).check()
        pending += request
        val result = try { audioManager.requestAudioFocus(request) } catch(t: Throwable) {
            try { release(request) } catch(cleanup: Throwable) { t.addSuppressed(cleanup) }
            throw t
        }
        if(result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { release(request); null }
        else {
            pending.remove(request)
            AutoCloseable { release(request) }
        }
    }
    private fun release(request: AudioFocusRequest) {
        pending += request
        check(manager.abandonAudioFocusRequest(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "系统未确认释放音频焦点" }
        pending.remove(request)
    }
    private fun cleanPending() {
        var error: Throwable? = null
        pending.toList().forEach { try { release(it) } catch(t: Throwable) { if(error == null) error = t else error!!.addSuppressed(t) } }
        error?.let { throw it }
    }
    @Volatile var empty = true
        private set
    private fun <T> changing(work: () -> T): T {
        empty = false
        return try { work() } finally { empty = owners.empty && pending.isEmpty() }
    }
    fun execute(plan: SystemControlPlan, token: RunToken): Any = changing {
        executeOnLane(plan, token)
    }
    private fun executeOnLane(plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        val persistent = plan.text("lifetime") == "PERSISTENT"
        val id = plan.text("focusId")
        if(plan.text("operation") == "RELEASE") {
            val count = owners.release(id, persistent, token.executionIdentity)
            cleanPending()
            return result(id, if(count == 0) "NO_OP" else "COMPLETED", mapOf("released" to count))
        }
        if(persistent) check(token.matchesCommand(currentCommand(token.commandId))) { "来源指令已禁用、删除、替换或未发布" }
        token.check()
        val lease = try {
            acquiringToken = token
            owners.request(id, persistent, token.executionIdentity, token.commandId, if(persistent) token.commandOrigin else null)
        } finally { acquiringToken = null }
        var releaseLeaseOnFailure = true
        try {
            token.check()
            if(persistent) try {
                if(!token.matchesCommand(currentCommand(token.commandId))) throw CapabilityUnavailable("申请期间来源指令已变更")
            } catch(t: Throwable) {
                // changed attempts every owned lease; a failed abandon stays for explicit recovery.
                releaseLeaseOnFailure = false
                try { owners.changed(setOf(token.commandId)) } catch(cleanup: Throwable) { t.addSuppressed(cleanup) }
                throw t
            }
            token.check()
            if(!persistent && lease != null) {
                // Execution completion must not block on AudioService. The module retains the owner
                // until this queued close succeeds; a failure remains recoverable through explicit release.
                val identity = token.executionIdentity
                token.retainUntilExecutionEnds(this) {
                    AutoCloseable { dispatch(this to identity) { changing { owners.executionEnded(identity) } } }
                }
            }
            return result(id, if(lease == null) "NO_OP" else "COMPLETED", mapOf("persistent" to persistent))
        } catch(t: Throwable) {
            // A repeated/shared request may not own a new lease. Never revoke its existing owner.
            if(releaseLeaseOnFailure) try { lease?.close() } catch(cleanup: Throwable) { t.addSuppressed(cleanup) }
            throw t
        }
    }

    private fun result(id: String, status: String, details: Map<String, Any>): Map<String, Any> =
        mapOf("userId" to user, "status" to status, "items" to listOf(mapOf("target" to id, "focusId" to id, "status" to status) + details))
    fun rulesChanged() = changing { owners.invalidateChanged { currentCommand(it)?.takeIf { value -> value.enabled } } }
    override fun close() = changing { owners.close(); cleanPending() }
}
