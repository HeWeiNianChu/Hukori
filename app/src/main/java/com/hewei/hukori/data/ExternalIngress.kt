package com.hewei.hukori.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import com.hewei.hukori.ipc.IHukoriExternalReceipt
import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import java.io.File
import com.hewei.hukori.runtime.ExternalAttachmentCapture
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Application-owned captures outlive the receiving window; temporary grants do not. */
class ExternalIngress(private val context: Context, private val repo: Repository) {
    init { repo.requireUserUnlocked() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
        repo.message.value=error.message ?: "分享附件等待清理"
    })
    private val root = File(context.filesDir, "external-shares")
    private val capturing = ConcurrentHashMap.newKeySet<String>()
    private val attachments = ExternalAttachmentCapture(root)
    private val reconcileRequests = Channel<com.hewei.hukori.ipc.IHukoriRuntime>(Channel.CONFLATED)
    private val reconciliation = scope.launch(start=CoroutineStart.LAZY) {
        for(runtime in reconcileRequests) {
            try { if(runtime.protocolVersion>=ExternalTriggers.MIN_RUNTIME_VERSION)reconcile(runtime) }
            catch(error:CancellationException) { throw error }
            catch(error:Exception) { repo.message.value=error.message ?: "分享附件等待清理" }
        }
    }
    private val tokens = context.getSharedPreferences("hukori-external-tokens", Context.MODE_PRIVATE)
    @Synchronized fun token(key: String): String {
        repo.requireUserUnlocked();repo.resumeStartup()
        return tokens.getString(key,null) ?: UUID.randomUUID().toString().also {
            check(tokens.edit().putString(key,it).commit()) { "无法保存调用密钥" }
        }
    }
    fun verify(key: String, value: String): Boolean {
        repo.requireUserUnlocked();repo.resumeStartup()
        val expected=tokens.getString(key,null) ?: return false
        return value.length<=256 && MessageDigest.isEqual(expected.toByteArray(),value.toByteArray())
    }
    fun link(tag:String)=ExternalTriggers.callLink(tag,token("call:$tag"))
    fun menuToken(id:String)=token("menu:$id")
    fun connected(runtime:com.hewei.hukori.ipc.IHukoriRuntime) {
        reconciliation.start()
        reconcileRequests.trySend(runtime)
    }
    /** Startup waits for real reconciliation; enqueuing [connected] alone is not completion. */
    internal suspend fun initialize(runtime:com.hewei.hukori.ipc.IHukoriRuntime,current:()->Boolean) {
        repo.requireUserUnlocked()
        if(current()&&runtime.protocolVersion>=ExternalTriggers.MIN_RUNTIME_VERSION)reconcile(runtime,current)
    }
    private suspend fun reconcile(runtime:com.hewei.hukori.ipc.IHukoriRuntime,
        current:()->Boolean={repo.runtime.value?.asBinder()==runtime.asBinder()}):ExternalOccurrenceSnapshot {
        val startedAt=attachments.snapshotRevision()
        val snapshot=Wire.json.decodeFromString<ExternalOccurrenceSnapshot>(runtime.activeExternalOccurrences)
        attachments.reconcile(snapshot,startedAt,current)
        return snapshot
    }
    fun receive(intent:Intent, source:String, publish:(ExternalReceipt)->Unit, id:String):Job {
        repo.resumeStartup()
        val observer=WeakReference(publish)
        return scope.launch {
            var submitted=false
            var admitted=false
            var hasAttachments=false
            try {
                synchronized(capturing) {
                    check(capturing.size<64 && capturing.add(id)) { "等待接收的外部事件过多" }
                    admitted=true
                }
                val values:Map<String,JsonElement>
                val provider:String
                when(intent.action) {
                    Intent.ACTION_SEND,Intent.ACTION_SEND_MULTIPLE -> {
                        provider=ExternalTriggers.SHARE
                        @Suppress("DEPRECATION")
                        val text=ExternalTriggers.shareText(intent.extras?.get(Intent.EXTRA_TEXT),intent.action==Intent.ACTION_SEND_MULTIPLE)
                        val uris=ArrayList<Uri>()
                        @Suppress("DEPRECATION")
                        if(intent.action==Intent.ACTION_SEND_MULTIPLE)uris.addAll(intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty())
                        else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let(uris::add)
                        intent.clipData?.let { clip ->
                            require(clip.itemCount<=ExternalTriggers.MAX_ATTACHMENTS) { "附件最多 16 份" }
                            repeat(clip.itemCount){clip.getItemAt(it).uri?.let(uris::add)}
                        }
                        val unique=uris.distinct()
                        require(unique.size<=ExternalTriggers.MAX_ATTACHMENTS) { "附件最多 16 份" }
                        require(text.isNotBlank() || unique.isNotEmpty()) { "分享内容为空" }
                        val captured=ArrayList<String>()
                        var bytes=0L
                        val budget=if(unique.isNotEmpty())attachments.begin(id).also { hasAttachments=true } else 0L
                        unique.forEachIndexed { index,uri ->
                            ensureActive()
                            require(uri.scheme=="content" && !uri.authority.orEmpty().startsWith(context.packageName+".")) { "附件必须来自分享应用授予访问权限的内容 URI" }
                            val output=attachments.file(id,index)
                            context.contentResolver.openInputStream(uri).use { input ->
                                requireNotNull(input) { "无法读取附件" }
                                output.outputStream().use { stream ->
                                    val buffer=ByteArray(64*1024)
                                    while(true) {
                                        ensureActive()
                                        val size=input.read(buffer)
                                        if(size<0)break
                                        bytes+=size
                                        require(bytes<=budget) { "分享附件超过本次可用容量（最多 64 MB）" }
                                        stream.write(buffer,0,size)
                                    }
                                }
                            }
                            captured+="content://${context.packageName}.external-shares/$id/$index"
                        }
                        if(hasAttachments)attachments.copied(id)
                        values=mapOf("sharedText" to JsonPrimitive(text),"sharedUri" to JsonPrimitive(captured.firstOrNull().orEmpty()),
                            "sharedUris" to JsonArray(captured.map(::JsonPrimitive)),"sharedMimeType" to JsonPrimitive(intent.type ?: "*/*"))
                    }
                    Intent.ACTION_PROCESS_TEXT -> {
                        provider=ExternalTriggers.MENU
                        val menuId=intent.getStringExtra("menuId").orEmpty()
                        check(verify("menu:$menuId",intent.getStringExtra("token").orEmpty())) { "菜单调用无效" }
                        repo.acquireExternalRuntime()
                        val entry=repo.externalMenuEntry(menuId)
                        val text=intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT) ?: error("未收到选中文本")
                        require(text.length<=ExternalTriggers.MAX_TEXT) { "选中文本过长" }
                        values=mapOf("menuId" to JsonPrimitive(menuId),"menuTitle" to JsonPrimitive(entry.title),"selectedText" to JsonPrimitive(text.toString()))
                    }
                    Intent.ACTION_VIEW -> if(intent.data?.scheme=="hukori") {
                        provider=ExternalTriggers.CALL
                        val call=ExternalTriggers.parseCall(intent.dataString.orEmpty())
                        check(verify("call:${call.tag}",call.token)) { "调用链接密钥无效" }
                        values=mapOf("callTag" to JsonPrimitive(call.tag),"callParams" to call.params,"callUri" to JsonPrimitive(call.publicUri))
                    } else {
                        provider=ExternalTriggers.BROWSER;values=ExternalTriggers.browserValues(intent.dataString.orEmpty())
                    }
                    else -> error("不支持此入口")
                }
                val runtime=repo.acquireExternalRuntime()
                check(runtime.protocolVersion>=ExternalTriggers.MIN_RUNTIME_VERSION) { "请加载支持分享与外部调用的新版模块" }
                val snapshot=if(hasAttachments)reconcile(runtime) else null
                if(!hasAttachments)connected(runtime)
                val event=TriggerEvent(id=id,provider=provider,userId=Process.myUid()/100000,
                    values=values+("sourceAppPkg" to JsonPrimitive(source.take(256))))
                ExternalTriggers.validateEvent(event)
                val payload=Wire.json.encodeToString(event)
                require(payload.toByteArray().size<=ExternalTriggers.MAX_EVENT_BYTES) { "分享内容超过事件容量" }
                ensureActive()
                // Cancellation cannot delete files after Binder accepted an execution.
                withContext(NonCancellable) {
                    if(hasAttachments)attachments.submitting(id,requireNotNull(snapshot).epoch)
                    submitted=true
                    runtime.submitExternal(payload,object:IHukoriExternalReceipt.Stub(){
                        override fun onChanged(value:String) {
                            val next=runCatching { Wire.json.decodeFromString<ExternalReceipt>(value) }.getOrNull() ?: return
                            if(next.id!=id)return
                            runCatching { observer.get()?.invoke(next) }
                            if(next.complete && hasAttachments)scope.launch { attachments.complete(id) }

                        }
                    })
                    if(hasAttachments)attachments.accepted(id)
                }
            } catch(error:Throwable) {
                // An uncertain Binder submission retains attachments until reconciliation proves no owner.
                runCatching { observer.get()?.invoke(ExternalReceipt(id,complete=true,error=error.message ?: "外部事件未完成")) }
            } finally {
                if(admitted) {
                    if(hasAttachments)withContext(NonCancellable) {
                        runCatching { attachments.finish(id,submitted) }.onFailure { repo.message.value=it.message ?: "分享附件等待清理" }
                    }
                    capturing.remove(id)
                }
            }
        }
    }
}
