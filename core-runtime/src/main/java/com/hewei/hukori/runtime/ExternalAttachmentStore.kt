package com.hewei.hukori.runtime

import com.hewei.hukori.model.ExternalOccurrenceSnapshot
import java.io.File
import java.util.UUID

/** Only a successful Binder return proves that an absent occurrence was never left in flight.
 * Ambiguous submissions stay quarantined until a receipt or a different runtime epoch proves exit.
 * Reconciliation runs on ingress/reconnect, never on a timer. All paths are application-owned.
 */
class ExternalAttachmentStore(private val root: File) {
    fun create(id: String) { check(directory(id).mkdirs()) { "无法创建分享临时目录" } }
    fun file(id: String, index: Int): File = resolve(root, id, index)
    fun retainedIds(): Set<String> = root.listFiles().orEmpty().filter { it.isDirectory && validId(it.name) }.mapTo(mutableSetOf()) { it.name }
    fun retainedBytes(excluding: Set<String> = emptySet()): Long = root.listFiles().orEmpty().filter { validId(it.name) && it.name !in excluding }.sumOf { folder ->
        folder.listFiles().orEmpty().filter { it.name.matches(Regex("[0-9]{1,2}")) }.sumOf(File::length)
    }
    fun submitting(id: String, epoch: String) {
        val dir = directory(id)
        if (dir.isDirectory) File(dir, "lease").writeText("pending\n$epoch")
    }
    fun accepted(id: String) {
        val marker = File(directory(id), "lease")
        if (marker.isFile) {
            val epoch = marker.readText().substringAfter('\n')
            val temporary=File(marker.parentFile,"lease-next")
            temporary.writeText("accepted\n$epoch")
            check(temporary.renameTo(marker)) { "无法保存附件接收状态" }
        }
    }
    fun release(id: String) { directory(id).takeIf(File::exists)?.let { check(it.deleteRecursively()) { "分享附件等待清理" } } }
    fun reconcile(snapshot: ExternalOccurrenceSnapshot, capturing: Set<String>): Set<String> {
        val released = mutableSetOf<String>()
        root.listFiles().orEmpty().filter { it.isDirectory && validId(it.name) && it.name !in capturing }.forEach { dir ->
            val marker = File(dir, "lease")
            val lease = marker.takeIf { it.isFile && it.length() <= 256 }?.readText()?.split('\n')
            val known = lease?.size == 2 && lease[0] in setOf("pending", "accepted")
            // No marker means capture never reached submit. A corrupt marker remains quarantined.
            if (!marker.exists() || known && (lease!![1] != snapshot.epoch || lease[0] == "accepted" && dir.name !in snapshot.active)) {
                release(dir.name); released += dir.name
            }
        }
        return released
    }
    private fun directory(id: String): File { require(validId(id)); return File(root, id) }
    companion object {
        fun validId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
        fun resolve(root: File, id: String, index: Int): File {
            require(validId(id) && index in 0..15) { "附件路径无效" }
            val directory = File(root, id)
            val file = File(directory, index.toString())
            require(directory.canonicalFile.parentFile == root.canonicalFile && file.canonicalFile.parentFile == directory.canonicalFile) { "附件路径无效" }
            return file
        }
    }
}
