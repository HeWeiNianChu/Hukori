package com.hewei.hukori.runtime

import android.app.Service
import android.content.Intent
import android.os.*
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.util.concurrent.*
import java.util.regex.Pattern

/** Sequential regex work in a caller-owned isolated process; only patterns survive requests. */
class HukoriTextWorkerService : Service() {
    private class Work(val id: String, val reply: Messenger) { lateinit var timeout: Runnable; var returned = false }
    private val main = Handler(Looper.getMainLooper())
    private var current: Work? = null
    private var owner = ""
    private var ownerUid = -1
    private var ownerBinder: IBinder? = null
    private val ownerDeath = IBinder.DeathRecipient { terminate() }
    private val patterns = object : LinkedHashMap<String, Pattern>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pattern>?) = size > 32
    }
    private val worker = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(1), { r -> Thread(r, "HukoriRegex") })
    private fun isolated() = Process.myUid() % 100000 in 90000..99999
    private fun terminate() { check(isolated()) { "文本服务没有运行在隔离进程" }; Process.killProcess(Process.myPid()) }
    private var available = false
    private fun failed(error: Throwable) {
        // Keep failures in this owned process's log; never use RuntimeInit crash reporting.
        android.util.Log.e("HukoriTextWorker", "Isolated text worker failure", error)
        if (isolated()) terminate()
    }
    override fun onCreate() {
        if (!isolated()) {
            android.util.Log.e("HukoriTextWorker", "Refusing a text worker outside an isolated process")
            return
        }
        Thread.setDefaultUncaughtExceptionHandler { _, error -> failed(error) }
        try { super.onCreate(); available = true } catch (error: Throwable) { failed(error) }
    }
    private fun reply(target: Messenger, id: String, error: String? = null, value: JsonElement? = null, rejected: Boolean = false, what: Int = 1): Boolean =
        runCatching { target.send(Message.obtain().apply { this.what = what; data = Bundle().apply {
            putString("id", id); putBoolean("rejected", rejected)
            if (error != null) putString("error", error.take(1024)) else if (value != null) putString("result", value.toString())
        } }) }.isSuccess
    private fun receive(message: Message) {
        val uid = message.sendingUid
        if (uid != Process.SYSTEM_UID && uid != applicationInfo.uid) return
        val requestedOwner = message.data.getString("owner").orEmpty()
        val id = message.data.getString("id").orEmpty()
        if (requestedOwner.length !in 1..128) return
        val target = message.replyTo ?: return
        if (message.what == 5) {
            if (owner.isEmpty()) {
                target.binder.linkToDeath(ownerDeath, 0)
                owner = requestedOwner; ownerUid = uid; ownerBinder = target.binder
            }
            val accepted = owner == requestedOwner && ownerUid == uid && ownerBinder == target.binder
            if (!reply(target, id, rejected = !accepted, what = 5) && accepted) terminate()
            return
        }
        if (message.what == 4) {
            // API26 shares a service instance. A rejected client can never retire its real owner.
            if (owner.isNotEmpty() && owner == requestedOwner && ownerUid == uid && ownerBinder == target.binder) terminate()
            return
        }
        if (id.length !in 1..128) return
        if (message.what == 3) {
            val job = current
            if (owner == requestedOwner && ownerUid == uid && ownerBinder == target.binder && job?.id == id && job.returned) {
                main.removeCallbacks(job.timeout); current = null
                if (!reply(target, id, what = 3)) terminate()
            }
            return
        }
        if (message.what != 1) return
        if (owner != requestedOwner || ownerUid != uid || ownerBinder != target.binder || current != null) {
            reply(target,id,"正则隔离服务忙，请求未执行",rejected=true); return
        }
        val provider = message.data.getString("provider").orEmpty()
        val raw = message.data.getString("configuration").orEmpty()
        if ((provider !in TextCapabilities.providers - TextCapabilities.PROCESS && provider != InputTargetMatchProtocol.PROVIDER) ||
            raw.toByteArray(Charsets.UTF_8).size > InputTargetMatchProtocol.MAX_WIRE_BYTES) {
            reply(target, id, "正则请求无效", rejected = true); return
        }
        val job = Work(id,target)
        job.timeout = Runnable { if (current === job) terminate() }
        current = job
        val deadline = message.data.getLong("deadlineNanos", Long.MAX_VALUE)
        if (deadline != Long.MAX_VALUE) main.postDelayed(job.timeout, textDeadlineDelayMillis(deadline))
        worker.execute {
            val outcome = runCatching {
                if (provider == InputTargetMatchProtocol.PROVIDER)
                    return@runCatching InputTargetMatchProtocol.evaluate(raw, patterns)
                val configuration = Wire.json.parseToJsonElement(raw).jsonObject.toMap()
                val plan = TextCapabilities.parse(ScriptNode(provider = provider, configuration = configuration), validatePattern = false)
                val compiled = TextCapabilities.compile(plan, patterns[plan.text("pattern")])
                patterns[plan.text("pattern")] = requireNotNull(compiled.pattern)
                val result = TextCapabilities.execute(compiled)
                val json: JsonElement = when (result) {
                    is Boolean -> JsonPrimitive(result)
                    is String -> JsonPrimitive(result)
                    is Map<*, *> -> buildJsonObject {
                        put("matched", result["matched"] as Boolean); put("count", result["count"] as Int)
                        put("matches", JsonArray((result["matches"] as List<*>).map { JsonPrimitive(it as String) }))
                    }
                    else -> error("未知正则结果")
                }
                require(json.toString().toByteArray(Charsets.UTF_8).size <= 512 * 1024) { "完整正则结果超出传输上限" }
                json
            }
            // This task is queued behind evaluation on the same single worker: evaluation has
            // actually returned before publishing an idle/acknowledgeable result.
            worker.execute { main.post {
                if (current === job) {
                    job.returned = true
                    if (!outcome.fold({ reply(target,id,value=it) }, { reply(target,id,it.message ?: it.javaClass.simpleName) })) terminate()
                }
            } }
        }
    }
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        try { receive(message) } catch (error: Throwable) { failed(error) }
        true
    })
    override fun onBind(intent: Intent): IBinder? = if (available) messenger.binder else null
    override fun onDestroy() {
        ownerBinder?.let { runCatching { it.unlinkToDeath(ownerDeath,0) } }
        if (available) terminate() // No native regex can outlive its sole owning service.
        super.onDestroy()
    }
}
