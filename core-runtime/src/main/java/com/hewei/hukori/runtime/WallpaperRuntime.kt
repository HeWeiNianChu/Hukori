package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.CompletableFuture

fun interface WallpaperPort {
    fun set(spec: WallpaperSpec, token: RunToken, complete: (Result<Map<String, Any?>>) -> Unit): AutoCloseable
}
object WallpaperRuntime {
    fun register(handlers: CapabilityHandlers, host: RuntimeHost, port: WallpaperPort) {
        handlers.registerPrepared(WallpaperAction.PROVIDER, { node ->
            val configured = WallpaperAction.parse(node, deferred = true)
            PreparedScript { bindings, token ->
                token.check(); host.checkScope(token.executionScope)
                val resolved = InputReferences.resolve(configured.image, RuntimeInputReferences(host, bindings)).value
                // Clipboard image validation does not admit HTTP or original-image assets.
                // Preserve wallpaper's own source contract while accepting screenshot results.
                val image = if(resolved is String) resolved else DeviceInteractions.imageReference(resolved)
                val spec = WallpaperAction.parse(ScriptNode(provider = WallpaperAction.PROVIDER, configuration = mapOf(
                    "image" to JsonPrimitive(image), "target" to JsonPrimitive(configured.target.name))))
                val future = CompletableFuture<Any?>()
                val handle = port.set(spec, token) { result -> result.fold(future::complete, future::completeExceptionally) }
                PendingAction(future) { handle.close() }
            }
        }, ConditionHandler { error("设置壁纸不能作为条件") })
    }
}
