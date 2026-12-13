package com.hewei.hukori.hook

import android.content.Context
import android.content.pm.PackageManager
import android.os.UserHandle
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*

/** Used only by the existing event worker, never by an intercepted method callback. */
internal class EventApplicationMetadata(private val context: () -> Context?) {
    private data class Metadata(val name: String?, val uid: Int?, val capturedAt: Long = android.os.SystemClock.elapsedRealtime())
    private val cache = object : LinkedHashMap<Pair<Int, String>, Metadata>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Int, String>, Metadata>?) = size > 512
    }
    @Synchronized fun enrich(event: TriggerEvent): TriggerEvent {
        if(event.provider !in ApplicationTriggers.ids && event.provider != ScreenshotTriggers.ID) return event
        val pkg = (event.values["packageName"] as? JsonPrimitive)?.contentOrNull ?: return event
        val key = event.userId to pkg
        val previous = if(event.provider == ApplicationTriggers.PACKAGE) cache.remove(key) else cache[key]
        val uninstalled = (event.values["event"] as? JsonPrimitive)?.contentOrNull == "UNINSTALLED"
        val metadata = if(uninstalled) previous else cache[key]?.takeIf { android.os.SystemClock.elapsedRealtime() - it.capturedAt < 30000 } ?: runCatching {
            val base = requireNotNull(context())
            val userContext = if(event.userId == android.os.Process.myUid() / 100000) base else
                Context::class.java.getMethod("createContextAsUser", UserHandle::class.java, Int::class.javaPrimitiveType)
                    .invoke(base, UserHandle.getUserHandleForUid(event.userId * 100000), 0) as Context
            @Suppress("DEPRECATION") val info = userContext.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS)
            Metadata(userContext.packageManager.getApplicationLabel(info).toString(), info.uid).also { cache[key] = it }
        }.getOrNull()
        val uid = (event.values["uid"] as? JsonPrimitive)?.intOrNull ?: metadata?.uid
        return event.copy(values = event.values + mapOf(
            "pkgName" to JsonPrimitive(pkg), "appName" to (metadata?.name?.let(::JsonPrimitive) ?: JsonNull),
            "uid" to (uid?.let(::JsonPrimitive) ?: JsonNull), "appId" to (uid?.let { JsonPrimitive(it % 100000) } ?: JsonNull)))
    }
}
