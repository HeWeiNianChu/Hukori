package com.hewei.hukori.data

import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.*
import java.util.Locale
import java.util.concurrent.*

/** On-demand app process owner: no TTS engine or engine service is created in system_server. */
class HukoriSpeechService : Service() {
    private val worker = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "HukoriSpeech").apply { isDaemon = true } }.apply {
        removeOnCancelPolicy = true; setKeepAliveTime(10, TimeUnit.SECONDS); allowCoreThreadTimeOut(true)
    }
    private val queue = SpeechQueue(::create)
    private data class Request(val callback: IHukoriSpeechResult, val death: IBinder.DeathRecipient, val timeout: ScheduledFuture<*>, val terminal: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(), @Volatile var epoch: Long = 0)
    private val requests = ConcurrentHashMap<String, Request>()
    private val admissions = Semaphore(32)
    private val initializing = HashMap<Long, TextToSpeech>()
    @Volatile private var closing = false
    private fun post(block: () -> Unit): Boolean = try { worker.execute {
        try { block() } catch(t: Throwable) { android.util.Log.e("HukoriSpeech", "Speech worker failure", t) }
    }; true } catch(_: RejectedExecutionException) { false }
    private fun caller() { check(Binder.getCallingUid() == Process.SYSTEM_UID) { "仅系统运行时可以朗读" } }
    private val binder = object : IHukoriSpeech.Stub() {
        override fun speak(requestId: String, configuration: String, result: IHukoriSpeechResult) {
            caller()
            if(requestId.length !in 1..100 || configuration.length > 32768) {
                result.finished(requestId, "朗读请求 ID 或配置长度无效"); return
            }
            if(closing || !admissions.tryAcquire()) { result.finished(requestId, "朗读队列已满或服务正在关闭"); return }
            if(!post {
                var registered: Request? = null
                var linked: IBinder.DeathRecipient? = null
                try {
                    check(!closing); require(requests.size < 32 && !requests.containsKey(requestId)) { "朗读请求过多或 ID 重复" }
                    val values = Wire.json.parseToJsonElement(configuration).jsonObject
                    val plan = DeviceInteractions.parse(ScriptNode(provider = DeviceInteractions.SPEAK, configuration = values))
                    val death = IBinder.DeathRecipient { post { queue.cancel(requestId) } }
                    result.asBinder().linkToDeath(death, 0); linked = death
                    val timeout = worker.schedule({ queue.cancel(requestId) }, 5, TimeUnit.MINUTES)
                    val request = Request(result, death, timeout); registered = request; requests[requestId] = request
                    queue.enqueue(requestId, plan).whenComplete { _, error ->
                        if(requests.remove(requestId, request)) {
                            request.timeout.cancel(false); runCatching { request.callback.asBinder().unlinkToDeath(request.death, 0) }; admissions.release()
                            runCatching { request.callback.finished(requestId, SpeechQueue.failureMessage(error)) }
                        }
                    }
                } catch(t: Throwable) {
                    registered?.let { if(requests.remove(requestId, it)) it.timeout.cancel(false) }
                    linked?.let { runCatching { result.asBinder().unlinkToDeath(it, 0) } }
                    admissions.release(); runCatching { result.finished(requestId, SpeechQueue.failureMessage(t)) }
                }
            }) { admissions.release(); result.finished(requestId, "朗读服务已关闭") }
        }
        override fun cancel(requestId: String) { caller(); post { queue.cancel(requestId) } }
    }
    override fun onBind(intent: Intent) = binder
    private fun create(epoch: Long) {
        val tts = TextToSpeech(applicationContext) { status -> post {
            val engine = initializing.remove(epoch) ?: return@post
            initializationDeadlines.remove(epoch)?.cancel(false)
            if(status != TextToSpeech.SUCCESS || closing) {
                failInitialization(epoch, engine, IllegalStateException("系统语音引擎初始化失败"))
            } else try { queue.ready(epoch, AndroidSpeechDriver(engine, epoch)) }
                catch(t: Throwable) { failInitialization(epoch, engine, t) }
        } }
        initializing[epoch] = tts
        // One startup deadline, removed on the callback. This never queries engine state.
        val deadline = worker.schedule({ initializationDeadlines.remove(epoch); initializing.remove(epoch)?.let { failInitialization(epoch, it, TimeoutException("语音引擎初始化超时")) } }, 20, TimeUnit.SECONDS)
        initializationDeadlines[epoch] = deadline
    }
    private fun failInitialization(epoch: Long, engine: TextToSpeech, error: Throwable) {
        // The queue retains this cleanup owner if shutdown fails, including a late callback.
        queue.ready(epoch, object : SpeechDriver {
            override fun speak(id: String, plan: SystemControlPlan) = error("语音引擎未初始化")
            override fun stop() { check(engine.stop() == TextToSpeech.SUCCESS) { "语音引擎未确认停止" } }
            override fun close() = engine.shutdown()
        }, error)
    }
    private val initializationDeadlines = HashMap<Long, ScheduledFuture<*>>()
    private fun terminal(epoch: Long, id: String, error: Throwable? = null) {
        if(requests[id]?.takeIf { it.epoch == epoch }?.terminal?.compareAndSet(false, true) == true) post { queue.finished(epoch, id, error) }
    }
    private inner class AndroidSpeechDriver(private val engine: TextToSpeech, private val epoch: Long) : SpeechDriver {
        private val defaultLanguage = engine.voice?.locale ?: engine.language ?: Locale.getDefault()
        init {
            initializationDeadlines.remove(epoch)?.cancel(false)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) { }
                override fun onDone(utteranceId: String) { terminal(epoch, utteranceId) }
                @Deprecated("Legacy engine callback") override fun onError(utteranceId: String) { onError(utteranceId, TextToSpeech.ERROR) }
                override fun onError(utteranceId: String, errorCode: Int) { terminal(epoch, utteranceId, IllegalStateException("语音引擎错误：$errorCode")) }
                override fun onStop(utteranceId: String, interrupted: Boolean) { terminal(epoch, utteranceId, CancellationException("语音引擎停止朗读")) }
            })
        }
        override fun speak(id: String, plan: SystemControlPlan) {
            requireNotNull(requests[id]).epoch = epoch
            val stream = when(plan.text("stream")) { "NOTIFICATION" -> AudioManager.STREAM_NOTIFICATION; "ALARM" -> AudioManager.STREAM_ALARM;
                "RING" -> AudioManager.STREAM_RING; "VOICE_CALL" -> AudioManager.STREAM_VOICE_CALL; "SYSTEM" -> AudioManager.STREAM_SYSTEM; else -> AudioManager.STREAM_MUSIC }
            val language = plan.text("language").takeIf(String::isNotEmpty)?.let(Locale::forLanguageTag) ?: defaultLanguage
            val supported = engine.setLanguage(language)
            check(supported >= TextToSpeech.LANG_AVAILABLE) { "语音引擎不支持此语言或尚未安装语音数据" }
            check(engine.setSpeechRate(plan.number("rate").toFloat()) == TextToSpeech.SUCCESS)
            check(engine.setPitch(plan.number("pitch").toFloat()) == TextToSpeech.SUCCESS)
            check(engine.setAudioAttributes(AudioAttributes.Builder().setLegacyStreamType(stream).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()) == TextToSpeech.SUCCESS)
            val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, plan.number("volume").toFloat() / 100f) }
            check(engine.speak(plan.text("text"), TextToSpeech.QUEUE_ADD, params, id) == TextToSpeech.SUCCESS) { "语音引擎拒绝朗读" }
        }
        override fun stop() { check(engine.stop() == TextToSpeech.SUCCESS) { "语音引擎未确认停止" } }
        override fun close() = engine.shutdown()
    }
    override fun onDestroy() {
        closing = true
        post {
            try {
                initializationDeadlines.values.forEach { it.cancel(false) }; initializationDeadlines.clear()
                initializing.toMap().forEach { (epoch, engine) ->
                    runCatching { failInitialization(epoch, engine, CancellationException("朗读服务已关闭")) }
                        .onFailure { android.util.Log.e("HukoriSpeech", "Engine shutdown retained for cleanup", it) }
                    initializing.remove(epoch)
                }
                queue.close()
            } finally { worker.shutdown() }
        }
        super.onDestroy()
    }
}
