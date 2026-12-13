package com.hewei.hukori.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.hewei.hukori.model.*
import java.io.Closeable

/** Picker results remain transient drafts. Only a confirmed parent-store commit enters here. */
internal object HukoriNetworkGrants {
    private data class Use(val uri: Uri, val write: Boolean, val systemUi: Boolean)
    private val transactions=java.util.concurrent.Semaphore(1,true)
    class Prepared internal constructor(private val rollback: () -> Unit, private val release: () -> Unit = {}) : Closeable {
        private var committed = false
        private val closed=java.util.concurrent.atomic.AtomicBoolean()
        fun committed() { check(!closed.get()); committed = true }
        override fun close() { if(closed.compareAndSet(false,true))try { if (!committed) rollback() } finally { release() } }
    }
    fun prepare(context: Context, rules: List<RuleDefinition>): Prepared {
        val uses = ArrayList<Use>()
        fun add(text: String, write: Boolean, identity: HukoriNetworkIdentity) {
            if (text.startsWith("content://") && !InputReferences.mayDeferValidation(text))
                uses += Use(Uri.parse(text), write, identity == HukoriNetworkIdentity.SYSTEM_UI)
        }
        fun request(spec: HukoriHttpRequestSpec) {
            add(spec.network.tls.clientPkcs12, false, spec.network.identity)
            if(spec.body.kind==HukoriHttpBodyKind.MULTIPART)
                spec.body.parts.filter { it.enabled && it.file }.forEach { add(it.value, false, spec.network.identity) }
        }
        rules.flatMap { NodeTree.walk(it.actions + it.conditions) }.forEach { node -> when (HukoriNetworkActions.providerOf(node)) {
            HukoriNetworkActions.HTTP -> HukoriNetworkActions.http(node).requests.filter { it.enabled }.forEach(::request)
            HukoriNetworkActions.DOWNLOAD -> HukoriNetworkActions.download(node).takeIf { it.operation == HukoriDownloadOperation.CREATE }?.let { spec ->
                request(spec.request)
                if (spec.destination.storage == HukoriDownloadStorage.SAF) add(spec.destination.directory, true, spec.destination.identity)
            }
        } }
        if(uses.isEmpty())return Prepared({})
        // Serialize confirmed URI-grant transactions, not runtime/management state. A failed
        // save cannot revoke flags provisionally shared by a simultaneous successful save.
        transactions.acquire()
        val acquired = ArrayList<Pair<Uri, Int>>()
        val delegated = ArrayList<Pair<Uri, Int>>()
        val resolver = context.contentResolver
        fun rollback() {
            // Never revoke an earlier user-owned grant. Only flags acquired for this failed save.
            delegated.forEach { (uri, flags) -> runCatching { context.revokeUriPermission("com.android.systemui", uri, flags) } }
            acquired.forEach { (uri, flags) -> runCatching { resolver.releasePersistableUriPermission(uri, flags) } }
        }
        try {
            uses.groupBy { it.uri }.forEach { (uri, entries) ->
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or if (entries.any { it.write }) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
                val before = resolver.persistedUriPermissions.firstOrNull { it.uri == uri }
                val held = (if (before?.isReadPermission == true) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                    (if (before?.isWritePermission == true) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                val missing = flags and held.inv()
                if (missing != 0) { resolver.takePersistableUriPermission(uri, flags); acquired += uri to missing }
                if (entries.any { it.systemUi }) {
                    context.grantUriPermission("com.android.systemui", uri, flags or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
                    // Existing permission may belong to another rule/task. Do not revoke a
                    // delegation unless its source grant was acquired by this save.
                    if (missing != 0) delegated += uri to missing
                }
            }
        } catch (error: Throwable) { rollback(); transactions.release(); throw IllegalArgumentException("文件或目录授权不可持久保存，请重新选择后保存父指令", error) }
        return Prepared(::rollback) { transactions.release() }
    }
}
