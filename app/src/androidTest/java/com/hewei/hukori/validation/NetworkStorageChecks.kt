package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import com.hewei.hukori.model.*
import com.hewei.hukori.network.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Real Binder/provider and production SAF storage, exclusively owned files and grants. */
object NetworkStorageChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        check(NetworkReleaseChecks.ownedPackage(runner.targetContext.packageName)) { "Direct storage checks require the owned unminified package" }
        val root = File(runner.targetContext.cacheDir, "hukori-network-storage-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val context = object : ContextWrapper(runner.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(root, "private").apply { mkdirs() }
        }
        val result = JSONObject().put("scope", "owned cross-UID DocumentsProvider / production SAF backend")
            .put("uid", android.os.Process.myUid()).put("root", root.path)
        val cases = JSONArray(); val cleanup = JSONArray()
        result.put("cases", cases).put("cleanup", cleanup)
        var failure: Throwable? = null
        var tree: Uri? = null
        var beginAttempted = false
        var persisted = false
        val runId = UUID.randomUUID().toString()
        val authority = runner.context.packageName + ".network.documents"
        val controlUri = Uri.parse("content://${runner.context.packageName}.network.fixture")
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val resolver = context.contentResolver
        fun control(method: String, fault: String = ""): Bundle = requireNotNull(resolver.call(controlUri, method, runId,
            Bundle().apply { putString("fault", fault) }))
        fun case(name: String, work: () -> Unit) {
            val row = JSONObject().put("name", name); val start = System.nanoTime()
            try { work(); row.put("passed", true) }
            catch (error: Throwable) { row.put("passed", false).put("error", android.util.Log.getStackTraceString(error)); throw error }
            finally {
                row.put("elapsedNs", System.nanoTime() - start); cases.put(row)
                runner.sendStatus(0, Bundle().apply { putString("storageCase", row.toString()) })
            }
        }
        fun documents(): Map<String, Uri> {
            val uri = requireNotNull(tree)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            return requireNotNull(resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)).use { cursor ->
                buildMap { while (cursor.moveToNext()) {
                    check(size < 64); put(cursor.getString(1), DocumentsContract.buildDocumentUriUsingTree(uri, cursor.getString(0)))
                } }
            }
        }
        fun bytes(uri: Uri) = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        try {
            case("persistable_tree_cross_uid") {
                beginAttempted = true
                val started = control("begin")
                tree = Uri.parse(requireNotNull(started.getString("tree")))
                check(tree!!.authority == authority && DocumentsContract.getTreeDocumentId(tree!!) == runId)
                check(started.getInt("providerUid") != android.os.Process.myUid())
                result.put("providerUid", started.getInt("providerUid")).put("tree", tree.toString())
                resolver.takePersistableUriPermission(tree!!, flags); persisted = true
                check(resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission })
                check(documents().isEmpty())
            }
            HukoriNetworkPrivateStore(context).use { store ->
                val backend = HukoriStorageBackend(context, HukoriNetworkIdentity.APPLICATION, store)
                val body = ByteArray(131089) { (it % 251).toByte() }
                fun spec(name: String, collision: HukoriDownloadCollision = HukoriDownloadCollision.RENAME) = HukoriDownloadSpec(
                    request = HukoriHttpRequestSpec(url = "https://example.invalid/owned-storage-no-network"),
                    destination = HukoriDownloadDestination(storage = HukoriDownloadStorage.SAF, directory = tree.toString(), fileName = name, collision = collision))
                fun stage(config: HukoriDownloadSpec): HukoriStorageBackend.Opened {
                    val opened = backend.open(UUID.randomUUID().toString(), config)
                    HukoriDescriptorTarget(requireNotNull(opened.descriptor)).use { it.write(0, body, body.size); it.force() }
                    return opened
                }
                fun commit(opened: HukoriStorageBackend.Opened, cancelled: () -> Boolean = { false }) = backend.commit(
                    HukoriStorageCommit(opened.lease.id, opened.lease.token, body.size.toLong(), digest(body)), cancelled)
                fun abort(opened: HukoriStorageBackend.Opened) = backend.abort(HukoriStorageAbort(opened.lease.id, opened.lease.token))
                lateinit var original: Uri
                case("publish_content_and_reopen") {
                    val config = spec("owned.bin"); val opened = stage(config); val saved = commit(opened)
                    check(saved.published && saved.path == null && !saved.atomicPublication && saved.sha256 == digest(body))
                    original = Uri.parse(requireNotNull(saved.uri)); check(bytes(original).contentEquals(body))
                    check(!File(saved.stage).exists())
                    HukoriNetworkPrivateStore(context).use { reopenedStore ->
                        val reopened = HukoriStorageBackend(context, HukoriNetworkIdentity.APPLICATION, reopenedStore).open(saved.id, config)
                        check(reopened.descriptor == null && reopened.lease.published && reopened.lease.uri == saved.uri)
                    }
                    check(documents().size == 1)
                }
                case("collision_rename_preserves_original") {
                    val saved = commit(stage(spec("owned.bin")))
                    check(saved.uri != original.toString() && documents().size == 2)
                    check(bytes(original).contentEquals(body) && bytes(Uri.parse(saved.uri)).contentEquals(body))
                }
                case("collision_error_preserves_original") {
                    val before = documents(); val opened = stage(spec("owned.bin", HukoriDownloadCollision.ERROR))
                    check((runCatching { commit(opened) }.exceptionOrNull() as? HukoriNetworkException)?.code == "FILE_EXISTS")
                    abort(opened); check(documents() == before && bytes(original).contentEquals(body) && !File(opened.lease.stage).exists())
                }
                case("overwrite_rejected_before_provider_write") {
                    val before = documents(); val opened = stage(spec("owned.bin", HukoriDownloadCollision.OVERWRITE))
                    check((runCatching { commit(opened) }.exceptionOrNull() as? HukoriNetworkException)?.code == "SAF_OVERWRITE")
                    abort(opened); check(documents() == before && bytes(original).contentEquals(body))
                }
                case("cancel_copy_aborts_only_owned_document") {
                    val before = documents(); val opened = stage(spec("cancel.bin")); var probes = 0
                    check(runCatching { commit(opened) { ++probes >= 3 } }.exceptionOrNull() is CancellationException)
                    check(documents().size == before.size + 1)
                    abort(opened); check(documents() == before && !File(opened.lease.stage).exists())
                }
                case("rename_committed_error_recovers_stable_id") {
                    val config = spec("recovered.bin"); val opened = stage(config)
                    control("fault", "rename-after")
                    try { check(runCatching { commit(opened) }.isFailure) } finally { control("fault") }
                    val recovered = backend.open(opened.lease.id, config)
                    check(recovered.descriptor == null && recovered.lease.published)
                    check(bytes(Uri.parse(recovered.lease.uri)).contentEquals(body))
                    val before = documents(); check(commit(opened).uri == recovered.lease.uri); check(documents() == before)
                }
                case("rename_unknown_retains_evidence_without_duplicate") {
                    val config = spec("unknown.bin"); val opened = stage(config)
                    control("fault", "rename-before")
                    try { check(runCatching { commit(opened) }.isFailure) } finally { control("fault") }
                    val before = documents()
                    check((runCatching { backend.open(opened.lease.id, config) }.exceptionOrNull() as? HukoriNetworkException)?.code == "PUBLICATION_UNKNOWN")
                    check(documents() == before && File(opened.lease.stage).exists())
                    result.put("retainedUnknownStage", opened.lease.stage)
                }
                case("revoked_tree_denies_publication") {
                    resolver.releasePersistableUriPermission(tree!!, flags); persisted = false
                    control("revoke")
                    val opened = stage(spec("revoked.bin"))
                    check(runCatching { commit(opened) }.isFailure)
                    abort(opened)
                    check(!File(opened.lease.stage).exists())
                    check(resolver.persistedUriPermissions.none { it.uri == tree })
                }
            }
        } catch (error: Throwable) { failure = error }
        finally {
            fun clean(name: String, work: () -> Unit) {
                val row = JSONObject().put("step", name)
                try { work(); row.put("passed", true) }
                catch (error: Throwable) {
                    row.put("passed", false).put("error", android.util.Log.getStackTraceString(error))
                    failure?.addSuppressed(error) ?: run { failure = error }
                } finally { cleanup.put(row) }
            }
            clean("persisted-tree-release") { if (persisted) resolver.releasePersistableUriPermission(tree!!, flags) }
            clean("owned-provider-tree-remove") { if (beginAttempted) check(control("end").getBoolean("removed")) }
            clean("owned-grant-absent") { check(resolver.persistedUriPermissions.none { it.uri == tree }) }
            result.put("passed", failure == null).put("testCount", cases.length())
            failure?.let { result.put("error", android.util.Log.getStackTraceString(it)) }
            try { java.nio.file.Files.write(File(root, "result.json").toPath(), result.toString(2).toByteArray(java.nio.charset.StandardCharsets.UTF_8)) }
            catch (error: Throwable) {
                result.put("exportError", android.util.Log.getStackTraceString(error))
                failure?.addSuppressed(error) ?: run { failure = error }
                result.put("passed", false)
            }
            runner.finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
                putString("stream", "HUKORI_NETWORK_STORAGE passed=${failure == null} cases=${cases.length()}\n$result")
            })
        }
    }
}
