package com.hewei.hukori.screentools.workerclient

import android.os.Build
import com.hewei.hukori.ipc.HukoriScreenToolBuffer
import com.hewei.hukori.ipc.HukoriScreenToolFrame
import com.hewei.hukori.model.ScreenToolWorkerProtocol
import com.hewei.hukori.screentools.inspire.ManagedBitmap
import com.hewei.hukori.screentools.inspire.imageeditor.model.HukoriEditorScene
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Suspending access to the authenticated app worker. The supplied dispatcher is borrowed. */
class HukoriToolGateway(
    private val client: HukoriToolWorkerClient,
    val io: CoroutineDispatcher,
    private val failed: (Throwable) -> Unit,
) {
    private val cleanupLock = Any()
    private val failedReleases = LinkedHashSet<AutoCloseable>()
    private val json = Json { encodeDefaults = true }
    val hasFailedReleases: Boolean get() = synchronized(cleanupLock) { failedReleases.isNotEmpty() }

    private fun release(owner: AutoCloseable?) {
        if (owner == null) return
        try { owner.close(); synchronized(cleanupLock) { failedReleases.remove(owner) } }
        catch (error: Throwable) {
            synchronized(cleanupLock) { failedReleases.add(owner) }
            try { failed(error) } catch (_: Throwable) { /* Preserve the actual failed owner. */ }
        }
    }
    fun retryReleases() {
        synchronized(cleanupLock) { failedReleases.toList() }.forEach(::release)
    }
    suspend fun ready(): Unit = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { client.close() }
        client.start { result -> result.fold({ continuation.resume(Unit) }, continuation::resumeWithException) }
    }

    private suspend fun request(operation: String, payload: JSONObject, frame: HukoriScreenToolFrame? = null,
                                scene: HukoriScreenToolBuffer? = null): HukoriToolWorkerClient.Reply =
        suspendCancellableCoroutine { continuation ->
            val pending = AtomicReference<HukoriToolWorkerClient.Request?>()
            continuation.invokeOnCancellation { pending.get()?.cancel() }
            if (!continuation.isActive) { release(frame); release(scene); return@suspendCancellableCoroutine }
            try {
                val request = client.execute(operation, payload, frame, scene) { result ->
                    result.fold({ reply ->
                        // The client closes its callback reply immediately. Take both FD owners
                        // synchronously, before dispatching the suspended consumer.
                        val owned = HukoriToolWorkerClient.Reply(reply.data, reply.takeFrame(), reply.takeBuffer())
                        continuation.resume(owned) { _, abandoned, _ -> release(abandoned) }
                    }, continuation::resumeWithException)
                }
                pending.set(request)
                if (!continuation.isActive) request.cancel()
            } catch (error: Throwable) { continuation.resumeWithException(error) }
        }

    suspend fun call(operation: String, payload: JSONObject = JSONObject()): JSONObject {
        check(!hasFailedReleases) { "前一工具资源未完成释放" }
        val reply = request(operation, payload)
        return try { reply.data } finally { release(reply) }
    }

    suspend fun preferences(): JSONObject = call("preferences").getJSONObject("preferences")
    /** API26 full-size writable FD supplied by the application worker. */
    suspend fun allocateFrame(width: Int, height: Int): HukoriScreenToolFrame {
        val reply = request("allocateImage", JSONObject().put("width", width).put("height", height))
        return try { requireNotNull(reply.takeFrame()) } finally { release(reply) }
    }
    suspend fun allocateBuffer(bytes: Int): HukoriScreenToolBuffer {
        val reply = request("allocateScene", JSONObject().put("bytes", bytes))
        return try { requireNotNull(reply.takeBuffer()) } finally { release(reply) }
    }
    suspend fun launch(context: android.content.Context, payload: JSONObject): Boolean = launchReply(context, payload).accepted
    suspend fun pickImage(context: android.content.Context): JSONObject = requireNotNull(
        launchReply(context, JSONObject().put("kind", "pickImage")).image)
    private suspend fun launchReply(context: android.content.Context, payload: JSONObject): HukoriToolWorkerClient.LaunchReply = suspendCancellableCoroutine { continuation ->
        val pending = AtomicReference<AutoCloseable?>()
        continuation.invokeOnCancellation { pending.get()?.close() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        try {
            val handle = client.launch(context,payload) { result ->
                result.fold({ continuation.resume(it) },continuation::resumeWithException)
            }
            pending.set(handle)
            if (!continuation.isActive) handle.close()
        } catch (error: Throwable) { continuation.resumeWithException(error) }
    }
    suspend fun segment(text: String): List<String> {
        val tokens = call("segment", JSONObject().put("text", text)).getJSONArray("tokens")
        return List(tokens.length()) { tokens.getString(it) }
    }

    suspend fun image(operation: String, payload: JSONObject = JSONObject()): ManagedBitmap {
        return decodeImage(request(operation, payload))
    }
    suspend fun rotate(image: ManagedBitmap, degrees: Int): ManagedBitmap {
        val frame = pack(image)
        return decodeImage(request("rotateImage", JSONObject().put("degrees", degrees), frame))
    }
    private suspend fun decodeImage(reply: HukoriToolWorkerClient.Reply): ManagedBitmap {
        var frame: HukoriScreenToolFrame? = null
        var result: ManagedBitmap? = null
        try {
            frame = requireNotNull(reply.takeFrame())
            withContext(io) { result = ManagedBitmap.from(requireNotNull(frame).decode()) }
            return requireNotNull(result).also { result = null }
        } finally { release(result); release(frame); release(reply) }
    }

    /** The returned descriptor is uniquely owned. Pixel packing never runs on the UI thread. */
    suspend fun pack(image: ManagedBitmap): HukoriScreenToolFrame {
        check(!hasFailedReleases) { "前一工具资源未完成释放" }
        val held = requireNotNull(image.acquire()) { "图片已释放" }
        var packed: HukoriScreenToolFrame? = null
        try {
            val bitmap = held.requireBitmap()
            if (Build.VERSION.SDK_INT >= 27) {
                withContext(io) { packed = HukoriScreenToolFrame.pack(bitmap) { error("此传输应使用 SharedMemory") } }
            } else {
                val reply = request("allocateImage", JSONObject().put("width", bitmap.width).put("height", bitmap.height))
                try { packed = requireNotNull(reply.takeFrame()); withContext(io) { requireNotNull(packed).write(bitmap) } }
                finally { release(reply) }
            }
            return requireNotNull(packed).also { packed = null }
        } finally { release(packed); release(held) }
    }

    private suspend fun packScene(scene: HukoriEditorScene): HukoriScreenToolBuffer {
        var buffer: HukoriScreenToolBuffer? = null
        try {
            val bytes = withContext(io) { scene.validate(); json.encodeToString(scene).toByteArray(Charsets.UTF_8) }
            require(bytes.size in 1..ScreenToolWorkerProtocol.MAX_SCENE_BYTES)
            if (Build.VERSION.SDK_INT >= 27) {
                withContext(io) { buffer = HukoriScreenToolBuffer.allocate(bytes.size) { error("此传输应使用 SharedMemory") } }
            } else {
                val reply = request("allocateScene", JSONObject().put("bytes", bytes.size))
                try { buffer = requireNotNull(reply.takeBuffer()) } finally { release(reply) }
            }
            withContext(io) { requireNotNull(buffer).write { it.at(0, bytes, bytes.size) }; requireNotNull(buffer).seal() }
            return requireNotNull(buffer).also { buffer = null }
        } finally { release(buffer) }
    }

    suspend fun sendImage(operation: String, image: ManagedBitmap, payload: JSONObject = JSONObject(),
                          scene: HukoriEditorScene? = null): JSONObject {
        var frame: HukoriScreenToolFrame? = pack(image)
        var sceneBuffer: HukoriScreenToolBuffer? = null
        try {
            sceneBuffer = scene?.let { packScene(it) }
            val transferredFrame = frame; val transferredScene = sceneBuffer
            frame = null; sceneBuffer = null
            val reply = request(operation, payload, transferredFrame, transferredScene)
            return try { reply.data } finally { release(reply) }
        } finally { release(frame); release(sceneBuffer) }
    }
}
