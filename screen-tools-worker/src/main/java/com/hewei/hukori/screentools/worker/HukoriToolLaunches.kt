package com.hewei.hukori.screentools.worker

import android.app.Activity
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.hewei.hukori.ipc.IHukoriScreenToolLaunchResult
import com.hewei.hukori.model.ScreenToolWorkerProtocol
import java.util.concurrent.ConcurrentHashMap

/** Application UID owns the URI grants. Each one-shot relay has a session-unique identity. */
internal class HukoriToolLaunches(
    private val context: Context,
    private val session: String,
    private val display: Int,
    private val pool: HukoriToolWorkPool,
    private val readImage: (Uri, HukoriToolCancellation) -> org.json.JSONObject,
    private val report: (Throwable) -> Unit,
    private val changed: () -> Unit,
) : AutoCloseable {
    private val entries = LinkedHashMap<String, Entry>()
    private var closed = false
    val isRetired: Boolean get() = synchronized(entries) { closed && entries.isEmpty() }

    fun prepare(id: String, target: Intent, callback: IHukoriScreenToolLaunchResult): PendingIntent {
        ScreenToolWorkerProtocol.validateId(id)
        val key = "$session/$id"
        val entry = Entry(id, key, target, callback)
        synchronized(entries) {
            check(!closed && entries.size < 8 && id !in entries) { "外部打开请求超过预算或已结束" }
            entries[id] = entry
            check(relays.putIfAbsent(key, entry) == null) { "外部打开请求身份重复" }
        }
        try {
            val intent = Intent(context, HukoriToolLaunchActivity::class.java).apply {
                data = Uri.Builder().scheme("hukori-tool-launch").authority("relay").appendPath(session).appendPath(id).build()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            }
            return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT).also {
                val cancel = synchronized(entry) { entry.pending = it; entry.cancelled }
                if (cancel) entry.cancel()
            }
        } catch (error: Throwable) { entry.fail(error); throw error }
    }
    fun cancel(id: String) { synchronized(entries) { entries[id] }?.cancel() }
    override fun close() {
        val current = synchronized(entries) { closed = true; entries.values.toList() }
        current.forEach { it.cancel() }
        changed()
    }

    internal inner class Entry(val id: String, val key: String, private val target: Intent,
                               private val callback: IHukoriScreenToolLaunchResult) {
        var pending: PendingIntent? = null
        var cancelled = false
        private var started = false
        private var finished = false
        private var retired = false
        private var retiring = false
        private var activity: Activity? = null
        private val picking = target.getBooleanExtra(HukoriToolIntents.PICK_IMAGE, false)
        private var selectionHandled = false
        private var importing = false
        private val importControl = HukoriToolCancellation(report)
        private var importTicket: HukoriToolWorkPool.Ticket? = null
        fun attach(value: Activity): Boolean = synchronized(this) {
            if (cancelled || retired || retiring || activity != null) false else { activity = value; true }
        }
        fun start(value: Activity) {
            val allowed = synchronized(this) {
                if (started && !cancelled) return
                if (cancelled || retired || activity !== value) false else { started = true; true }
            }
            if (!allowed) { value.finish(); return }
            try {
                val options = ActivityOptions.makeBasic().setLaunchDisplayId(display)
                val launched = Intent(target)
                if (launched.getBooleanExtra(HukoriToolIntents.FREEFORM, false)) {
                    val method = if (android.os.Build.VERSION.SDK_INT >= 28)
                        org.lsposed.hiddenapibypass.HiddenApiBypass.getDeclaredMethod(ActivityOptions::class.java,
                            "setLaunchWindowingMode", Int::class.javaPrimitiveType!!)
                    else ActivityOptions::class.java.getDeclaredMethod("setLaunchStackId", Int::class.javaPrimitiveType!!)
                    method.apply { isAccessible = true }.invoke(options, if (android.os.Build.VERSION.SDK_INT >= 28) 5 else 2)
                }
                launched.removeExtra(HukoriToolIntents.FREEFORM)
                launched.removeExtra(HukoriToolIntents.PICK_IMAGE)
                // The visible, app-owned relay is the actual caller, so image URI grants
                // are issued by their provider UID instead of system_server/root.
                if (picking) value.startActivityForResult(launched, PICK_REQUEST, options.toBundle())
                else { value.startActivity(launched, options.toBundle()); result("ACCEPTED", ""); value.finish() }
            } catch (error: Throwable) { report(error); result("FAILED", error.message.orEmpty()); value.finish() }
        }
        fun selection(value: Activity, requestCode: Int, resultCode: Int, data: Intent?) {
            if (requestCode != PICK_REQUEST) return
            synchronized(this) {
                if (!picking || selectionHandled || activity !== value || retired || cancelled) return
                selectionHandled = true
            }
            val uri = data?.data
            if (resultCode != Activity.RESULT_OK || uri == null) {
                result("CANCELLED", "图片选择已取消"); value.finish(); return
            }
            synchronized(this) { importing = true }
            val completed = java.util.concurrent.atomic.AtomicBoolean()
            fun finishImport() {
                if (!completed.compareAndSet(false, true)) return
                synchronized(this) { importing = false; importTicket = null }
                finishActivity()
                retire()
            }
            try {
                val ticket = pool.submit(false, {
                    try {
                        val image = readImage(uri, importControl)
                        importControl.ensureActive()
                        if (synchronized(this) { if (finished || cancelled) false else { finished = true; true } })
                            callback.selected(id, image.toString().also(ScreenToolWorkerProtocol::validatePayload))
                    } catch (error: Throwable) { report(error); result("FAILED", error.message.orEmpty()) }
                    finally { finishImport() }
                }, { result("FAILED", "图片读取未执行"); finishImport() })
                val stop = synchronized(this) { if (!completed.get()) importTicket = ticket; cancelled }
                if (stop) { importControl.cancel(); ticket.removeQueued() }
            } catch (error: java.util.concurrent.RejectedExecutionException) { report(error) }
        }
        private fun finishActivity() {
            val current = synchronized(this) { activity } ?: return
            if (!main.post { try { current.finish() } catch (error: Throwable) { report(error) } })
                report(IllegalStateException("外部打开界面尚未退出"))
        }
        private fun result(status: String, message: String) {
            if (synchronized(this) { if (finished) false else { finished = true; true } })
                try { callback.complete(id, status, message.take(2048)) } catch (error: Throwable) { report(error) }
        }
        fun fail(error: Throwable) { report(error); result("FAILED",error.message.orEmpty()); cancel() }
        fun cancel() {
            val (pi, current) = synchronized(this) { cancelled = true; pending to activity }
            // Cancel prevents an unused capability from launching later. An already entered
            // Activity launch is never replayed or described as undone.
            try { pi?.cancel(); synchronized(this) { pending = null } }
            catch (error: Throwable) { report(error); return }
            result("CANCELLED", if (started) "已提交请求的外部效果可能已经发生" else "打开请求已取消")
            importControl.cancel()
            synchronized(this) { importTicket }?.removeQueued()
            if (current == null) retire()
            else finishActivity()
        }
        fun destroyed(value: Activity) {
            synchronized(this) { if (activity !== value) return; activity = null }
            if (!finished) result("CANCELLED", "外部打开界面在提交前结束")
            retire()
        }
        private fun retire() {
            val pi = synchronized(this) { if (retired || retiring || activity != null || importing) return; retiring = true; pending }
            try { pi?.cancel() } catch (error: Throwable) { synchronized(this) { retiring = false }; report(error); return }
            synchronized(this) { pending = null; retired = true }
            relays.remove(key, this)
            synchronized(entries) { entries.remove(id, this) }
            try { callback.retired(id) } catch (error: Throwable) { report(error) }
            changed()
        }
    }
    companion object {
        private val main = Handler(Looper.getMainLooper())
        private const val PICK_REQUEST = 7041
        private val relays = ConcurrentHashMap<String, HukoriToolLaunches.Entry>()
        fun find(uri: Uri?): HukoriToolLaunches.Entry? {
            if (uri?.scheme != "hukori-tool-launch" || uri.authority != "relay" || uri.pathSegments.size != 2) return null
            return relays[uri.pathSegments.joinToString("/")]
        }
    }
}

/** Never exported. The system receives only an immutable one-shot PendingIntent to this relay. */
class HukoriToolLaunchActivity : Activity() {
    private var entry: HukoriToolLaunches.Entry? = null
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        try {
            val selected = HukoriToolLaunches.find(intent.data)
            if (selected == null || !selected.attach(this)) finish() else entry = selected
        } catch (error: Throwable) { HukoriWorkerDiagnostics(applicationContext).record(error); finish() }
    }
    override fun onResume() {
        super.onResume()
        try { entry?.start(this) ?: finish() }
        catch (error: Throwable) { entry?.fail(error); finish() }
    }
    @Deprecated("Legacy Activity callback is used without an ActivityResultRegistry in this private relay")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        try { entry?.selection(this, requestCode, resultCode, data) }
        catch (error: Throwable) { entry?.fail(error); finish() }
    }
    override fun onDestroy() {
        try { super.onDestroy(); entry?.destroyed(this); entry = null }
        catch (error: Throwable) { HukoriWorkerDiagnostics(applicationContext).record(error) }
    }
}
