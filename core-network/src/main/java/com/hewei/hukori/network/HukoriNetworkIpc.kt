package com.hewei.hukori.network

import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.encodeToStream
import java.io.Closeable
import java.util.concurrent.*
import java.util.concurrent.atomic.*

@Serializable data class HukoriHttpInvocation(val spec:HukoriHttpRequestSpec,val session:String)
@Serializable data class HukoriTransferInvocation(val spec:HukoriDownloadSpec,val taskId:String,val checkpoint:HukoriDownloadCheckpoint)
object HukoriNetworkIpc {
    const val VERSION=1
    const val SMALL_BYTES=64*1024
    const val PAYLOAD_BYTES=12*1024*1024
    @OptIn(ExperimentalSerializationApi::class)
    inline fun <reified T> encode(value: T, maximum: Int = PAYLOAD_BYTES): String {
        val bytes = java.io.ByteArrayOutputStream()
        val bounded = object : java.io.OutputStream() {
            override fun write(value: Int) {
                if (bytes.size() >= maximum) throw HukoriNetworkException("RESULT_TOO_LARGE", "网络结果超过跨进程预算")
                bytes.write(value)
            }
            override fun write(value: ByteArray, offset: Int, length: Int) {
                if (length > maximum - bytes.size()) throw HukoriNetworkException("RESULT_TOO_LARGE", "网络结果超过跨进程预算")
                bytes.write(value, offset, length)
            }
        }
        Wire.json.encodeToStream(value, bounded)
        return bytes.toString(Charsets.UTF_8.name())
    }
    fun receive(file:ParcelFileDescriptor?):ParcelFileDescriptor? = file?.let {
        try { ParcelFileDescriptor.dup(it.fileDescriptor) }
        finally { if(Binder.getCallingPid()!=Process.myPid())it.close() }
    }
    fun read(file:ParcelFileDescriptor):String=ParcelFileDescriptor.AutoCloseInputStream(file).readBounded(PAYLOAD_BYTES).toString(Charsets.UTF_8)
    fun event(callback:IHukoriNetworkCallback,id:String,kind:String,payload:String="",file:ParcelFileDescriptor?=null) {
        require(payload.toByteArray().size<=SMALL_BYTES); callback.event(id,kind,payload,file)
    }
    fun large(callback:IHukoriNetworkCallback,id:String,kind:String,payload:String,cancel:AtomicReference<ParcelFileDescriptor?>,cancelled:()->Boolean={false}) {
        val bytes=payload.toByteArray(); require(bytes.size<=PAYLOAD_BYTES)
        val pipe=ParcelFileDescriptor.createReliablePipe()
        cancel.set(pipe[1])
        try {
            if(cancelled())throw CancellationException()
            pipe[0].use { callback.event(id,kind,"",it) }
            ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) }
        } finally { cancel.compareAndSet(pipe[1],null); runCatching{pipe[0].close()}; runCatching{pipe[1].close()} }
    }
}

data class HukoriNetworkReply(val kind:String,val payload:String,val file:ParcelFileDescriptor?=null):Closeable { override fun close() { file?.close() } }
/** Terminal/death is the retirement boundary; progress/cancel/uncertain Binder delivery is not. */
class HukoriNetworkPeerClient(private val io: Executor, private val expectedUid: Int) {
    fun call(host: IHukoriNetworkHost, id: String, operation: String, payload: String, file: ParcelFileDescriptor? = null,
             progress: (HukoriNetworkReply) -> Unit = {}, complete: (Result<HukoriNetworkReply>) -> Unit): Closeable {
        val ended = AtomicBoolean(); val cancelled = AtomicBoolean(); val terminalReceived = AtomicBoolean()
        val received = AtomicReference<ParcelFileDescriptor?>()
        val progressValue = AtomicReference<HukoriNetworkReply?>(); val progressQueued = AtomicBoolean()
        val localFailure = AtomicReference<Throwable?>()
        val delivery = Any()
        lateinit var death: IBinder.DeathRecipient
        fun done(result: Result<HukoriNetworkReply>) {
            if (!ended.compareAndSet(false, true)) { result.getOrNull()?.close(); return }
            runCatching { host.asBinder().unlinkToDeath(death, 0) }
            runCatching { received.getAndSet(null)?.close() }
            progressValue.getAndSet(null)?.close()
            val error = localFailure.get()?.takeUnless {
                // A later authenticated successful terminal resolves an uncertain submit. Do
                // not discard a confirmed published URI and strand its ownership as "unknown".
                result.isSuccess && it is HukoriNetworkException && it.code=="IPC_DELIVERY_UNKNOWN"
            }
            val actual = if (error == null) result else { result.getOrNull()?.close(); Result.failure(error) }
            synchronized(delivery) { try { complete(actual) } catch (_: Throwable) { actual.getOrNull()?.close() } }
        }
        fun cancel() {
            if (!cancelled.compareAndSet(false, true)) return
            runCatching { received.getAndSet(null)?.close() }
            try { host.cancel(id) }
            catch (_: DeadObjectException) { done(Result.failure(HukoriNetworkException("BACKEND_DIED", "原网络或保存后端已断开"))) }
            catch (_: Throwable) { /* Unknown cancel delivery is not proof of actual exit. */ }
        }
        fun failedProgress(error: Throwable) { localFailure.compareAndSet(null, error); cancel() }
        death = IBinder.DeathRecipient { done(Result.failure(HukoriNetworkException("BACKEND_DIED", "原网络或保存后端已断开"))) }
        var submitted = false
        try {
            require(host.version == HukoriNetworkIpc.VERSION) { "网络后端协议不匹配" }
            host.asBinder().linkToDeath(death, 0)
            submitted = true
            host.invoke(id, operation, payload, file, object : IHukoriNetworkCallback.Stub() {
                override fun event(requestId: String, kind: String, data: String, descriptor: ParcelFileDescriptor?) {
                    val callingUid = Binder.getCallingUid()
                    val incoming = try { HukoriNetworkIpc.receive(descriptor) } catch (error: Throwable) {
                        if (callingUid == expectedUid && requestId == id) {
                            if (kind == "progress") failedProgress(error) else done(Result.failure(error))
                        }
                        return
                    }
                    if (callingUid != expectedUid || requestId != id || ended.get()) { incoming?.close(); return }
                    if (data.toByteArray().size > HukoriNetworkIpc.SMALL_BYTES) {
                        incoming?.close()
                        val error = HukoriNetworkException("INVALID_REPLY", "网络回复超过控制消息预算")
                        if (kind == "progress") failedProgress(error) else done(Result.failure(error))
                        return
                    }
                    if (kind == "progress") {
                        incoming?.close()
                        synchronized(delivery) {
                            // Publication and terminal draining share the same boundary. A
                            // progress callback that lost this race cannot leave a retained slot.
                            if (ended.get() || terminalReceived.get()) return
                            progressValue.getAndSet(HukoriNetworkReply(kind, data))?.close()
                        }
                        if (progressQueued.compareAndSet(false, true)) try { io.execute {
                            progressQueued.set(false)
                            synchronized(delivery) {
                                progressValue.getAndSet(null)?.use { value ->
                                    if (!ended.get()) try { progress(value) } catch (error: Throwable) { failedProgress(error) }
                                }
                            }
                        } } catch (error: Throwable) { progressQueued.set(false); failedProgress(error) }
                        return
                    }
                    if (!terminalReceived.compareAndSet(false, true)) { incoming?.close(); return }
                    try { io.execute {
                        if (ended.get()) { incoming?.close(); return@execute }
                        try {
                            // Drain the latest fsynced checkpoint before a terminal reply, even
                            // if another executor worker delivered the reply ahead of its progress.
                            synchronized(delivery) {
                                progressValue.getAndSet(null)?.use { value ->
                                    if (!ended.get()) try { progress(value) } catch (error: Throwable) { localFailure.compareAndSet(null, error) }
                                }
                            }
                            if (kind == "opened") done(Result.success(HukoriNetworkReply(kind, data, incoming)))
                            else {
                                received.set(incoming)
                                if (cancelled.get() || ended.get()) incoming?.close()
                                val text = if (incoming != null) HukoriNetworkIpc.read(incoming) else data
                                received.compareAndSet(incoming, null)
                                if (kind == "error") {
                                    val error = Wire.json.decodeFromString<HukoriNetworkError>(text)
                                    done(Result.failure(HukoriNetworkException(error.code, error.message)))
                                } else done(Result.success(HukoriNetworkReply(kind, text)))
                            }
                        } catch (error: Throwable) { incoming?.close(); done(Result.failure(error)) }
                    } } catch (error: Throwable) { incoming?.close(); done(Result.failure(error)) }
                }
            })
        } catch (error: Throwable) {
            if (submitted && error is RemoteException && error !is DeadObjectException) {
                // A failed synchronous transact can have reached invoke. Keep the death link
                // and callback; never reopen/overwrite a target on this ambiguous result.
                localFailure.compareAndSet(null, HukoriNetworkException("IPC_DELIVERY_UNKNOWN", "网络后端提交结果未知；等待实际结束，未重复提交"))
                cancel()
            } else done(Result.failure(if (error is DeadObjectException) HukoriNetworkException("BACKEND_DIED", "原网络或保存后端已断开") else error))
        }
        return Closeable { cancel() }
    }
}
