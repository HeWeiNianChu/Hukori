package com.hewei.hukori.network

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import com.hewei.hukori.model.*
import kotlinx.serialization.Serializable
import okio.sink
import okio.source
import okio.buffer
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.*
import java.util.UUID

@Serializable enum class HukoriPublicationPhase { STAGING, READY, DIRECTORY_LINK, DIRECTORY_RENAME, DIRECTORY_CREATE, DIRECTORY_COPY, SAF_CREATE, SAF_COPY, SAF_RENAME, PUBLISHED }
@Serializable data class HukoriStorageLease(
    val id: String, val token: String, val requestDigest: String, val destination: HukoriDownloadDestination,
    val stage: String, val fileKey: String, val proposedPath: String? = null, val uri: String? = null, val path: String? = null,
    val published: Boolean = false, val size: Long = 0, val sha256: String? = null,
    val phase: HukoriPublicationPhase = HukoriPublicationPhase.STAGING, val documentUri: String? = null,
    val proposedName: String? = null, val publishedFileKey: String? = null, val atomicPublication: Boolean = true,
)
@Serializable data class HukoriStorageOpen(val taskId: String, val spec: HukoriDownloadSpec)
@Serializable data class HukoriStorageCommit(val taskId: String, val token: String, val size: Long, val sha256: String? = null)
@Serializable data class HukoriStorageAbort(val taskId: String, val token: String, val requestDigest: String = "")

class HukoriStorageBackend(private val context: Context, private val identity: HukoriNetworkIdentity, private val store: HukoriNetworkPrivateStore) {
    data class Opened(val lease: HukoriStorageLease, val descriptor: ParcelFileDescriptor?)
    private val publisher = HukoriDirectoryPublisher(::write)
    // OPEN/COMMIT/ABORT for the same task are serialized, not all files on one global I/O lock.
    private val owners = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private inline fun <T> owned(id: String, work: () -> T): T {
        if (!owners.add(id)) throw HukoriNetworkException("STORAGE_BUSY", "此任务的保存操作仍在执行")
        return try { work() } finally { owners.remove(id) }
    }
    private fun write(lease: HukoriStorageLease) = store.put("lease", lease.id, Wire.json.encodeToString(lease))
    private fun read(id: String) = store.get("lease", id)?.let { Wire.json.decodeFromString<HukoriStorageLease>(it) }
    fun open(taskId: String, spec: HukoriDownloadSpec): Opened = owned(taskId) {
        require(taskId.matches(Regex("[a-fA-F0-9-]{36}")))
        require(spec.destination.identity == identity)
        if (spec.destination.storage == HukoriDownloadStorage.SAF && identity == HukoriNetworkIdentity.SYSTEM_UI)
            context.contentResolver.takePersistableUriPermission(Uri.parse(spec.destination.directory), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val digest = downloadDigest(spec)
        read(taskId)?.let { existing ->
            require(existing.requestDigest == digest && existing.destination == spec.destination) { "暂存任务不属于此请求或保存身份" }
            val actual = if (existing.destination.storage == HukoriDownloadStorage.DIRECTORY) publisher.recover(existing) else recoverDocument(existing)
            // Publication intent freezes the verified staging inode, even after process death.
            if (actual.published || actual.phase != HukoriPublicationPhase.STAGING) return@owned Opened(actual, null)
            val descriptor = HukoriOwnedFiles.descriptor(HukoriDirectoryPublisher.verifyStage(actual), true, expectedKey = actual.fileKey)
            return@owned Opened(actual, descriptor.descriptor)
        }
        val directory = if (spec.destination.storage == HukoriDownloadStorage.SAF) File(context.noBackupFilesDir, "hukori-download-staging")
            else spec.destination.directory.takeIf { it.isNotBlank() }?.let(::File)
                ?: File(context.getExternalFilesDir(null) ?: context.filesDir, "Downloads")
        if (!directory.isDirectory && !directory.mkdirs()) throw HukoriNetworkException("DIRECTORY_PERMISSION", "当前保存身份无法创建目标目录")
        val stage = File(directory.canonicalFile, ".hukori-$taskId-${UUID.randomUUID()}.part")
        // The same exclusive-create descriptor supplies the identity and the download handle.
        // A later pathname lookup must never adopt a replacement as our newly-created file.
        val opened = HukoriOwnedFiles.descriptor(stage, true, createNew = true)
        try {
            val lease = HukoriStorageLease(taskId, UUID.randomUUID().toString(), digest, spec.destination, stage.absolutePath, opened.fileKey)
            write(lease)
            Opened(lease, opened.descriptor)
        } catch (error: Throwable) {
            try { opened.descriptor.close() } catch (close: Throwable) { error.addSuppressed(close) }
            try { if (HukoriDirectoryPublisher.key(stage) == opened.fileKey) Files.delete(stage.toPath()) }
            catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
    }
    fun commit(command: HukoriStorageCommit, cancelled: () -> Boolean): HukoriStorageLease = owned(command.taskId) {
        var lease = requireNotNull(read(command.taskId))
        require(lease.token == command.token)
        lease = if (lease.destination.storage == HukoriDownloadStorage.DIRECTORY) publisher.recover(lease) else recoverDocument(lease)
        if (lease.published) return@owned lease
        val stage = HukoriDirectoryPublisher.verifyStage(lease)
        HukoriOwnedFiles.channel(stage, true, lease.fileKey).use { opened ->
            val channel = opened.channel
            val lock = try { channel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
            if (lock == null) throw HukoriNetworkException("STORAGE_BUSY", "旧传输仍在使用暂存文件，未发布或重写")
            lock.use {
                require(channel.size() == command.size) { "暂存文件长度与下载结果不一致" }
                if (cancelled()) throw java.util.concurrent.CancellationException()
                if (lease.phase == HukoriPublicationPhase.STAGING) {
                    channel.force(true)
                    lease = lease.copy(size = command.size, sha256 = command.sha256, phase = HukoriPublicationPhase.READY)
                    write(lease)
                } else require(lease.size == command.size && lease.sha256 == command.sha256)
                if (lease.destination.storage == HukoriDownloadStorage.DIRECTORY) publisher.commit(lease, cancelled)
                else publishDocument(lease, stage, cancelled)
            }
        }
    }
    private fun recoverDocument(lease: HukoriStorageLease): HukoriStorageLease {
        if (lease.published) { cleanupStage(lease); return lease }
        if (lease.phase == HukoriPublicationPhase.SAF_CREATE) HukoriDirectoryPublisher.unknown()
        if (lease.phase != HukoriPublicationPhase.SAF_RENAME) return lease
        // Some providers retain the document ID on rename; only that exact owned URI can
        // prove success. A same-named document is not sufficient evidence of ownership.
        val uri = lease.documentUri?.let(Uri::parse) ?: HukoriDirectoryPublisher.unknown()
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE)
        val confirmed = runCatching { context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            cursor.moveToFirst() && cursor.getString(0) == lease.proposedName && !cursor.isNull(1) && cursor.getLong(1) == lease.size
        } == true }.getOrDefault(false)
        if (!confirmed) HukoriDirectoryPublisher.unknown()
        val saved = lease.copy(published = true, phase = HukoriPublicationPhase.PUBLISHED, uri = uri.toString(), path = null)
        write(saved)
        cleanupStage(saved)
        return saved
    }
    private fun publishDocument(initial: HukoriStorageLease, stage: File, cancelled: () -> Boolean): HukoriStorageLease {
        var lease = initial
        if (lease.destination.collision == HukoriDownloadCollision.OVERWRITE)
            throw HukoriNetworkException("SAF_OVERWRITE", "SAF 没有通用原子覆盖协议，请选择自动改名或同名失败")
        val resolver = context.contentResolver
        if (lease.phase != HukoriPublicationPhase.SAF_COPY) {
            val tree = Uri.parse(lease.destination.directory)
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val names = resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
                val result = HashSet<String>()
                while (cursor.moveToNext()) {
                    if (result.size >= 10000) throw HukoriNetworkException("DIRECTORY_BUDGET", "目录条目超过安全预算")
                    result += cursor.getString(0)
                }; result
            } ?: throw HukoriNetworkException("DIRECTORY_PERMISSION", "当前保存身份无法读取所选 SAF 目录")
            var name = lease.destination.fileName; var index = 0
            while (name in names) {
                if (lease.destination.collision == HukoriDownloadCollision.ERROR) throw HukoriNetworkException("FILE_EXISTS", "目录中已存在同名文件")
                name = HukoriDirectoryPublisher.candidate(lease.destination.fileName, ++index)
            }
            lease = lease.copy(phase = HukoriPublicationPhase.SAF_CREATE, proposedName = name, atomicPublication = false)
            write(lease)
            val document = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", ".hukori-${lease.id}.part")
                ?: throw HukoriNetworkException("SAF_CREATE", "文档提供器无法确认已创建文件，请核对目录")
            lease = lease.copy(phase = HukoriPublicationPhase.SAF_COPY, documentUri = document.toString())
            write(lease)
        }
        val temporary = Uri.parse(requireNotNull(lease.documentUri))
        // Validate the staging FD before opening/truncating the task-owned provider document.
        val sourceDescriptor = HukoriOwnedFiles.descriptor(stage, false, expectedKey = lease.fileKey)
        sourceDescriptor.descriptor.use { descriptor ->
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).source().buffer().use { source ->
                requireNotNull(resolver.openOutputStream(temporary, "wt")).sink().buffer().use { sink ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        if (cancelled()) throw java.util.concurrent.CancellationException()
                        val count = source.read(buffer)
                        if (count < 0) break
                        sink.write(buffer, 0, count)
                    }
                    sink.flush()
                }
            }
        }
        if (cancelled()) throw java.util.concurrent.CancellationException()
        lease = lease.copy(phase = HukoriPublicationPhase.SAF_RENAME)
        write(lease)
        val final = DocumentsContract.renameDocument(resolver, temporary, requireNotNull(lease.proposedName))
            ?: HukoriDirectoryPublisher.unknown()
        val saved = lease.copy(published = true, phase = HukoriPublicationPhase.PUBLISHED, uri = final.toString(), path = null)
        write(saved)
        cleanupStage(saved)
        return saved
    }
    private fun cleanupStage(lease: HukoriStorageLease) {
        val stage=File(lease.stage)
        if(stage.exists() && HukoriDirectoryPublisher.key(stage)==lease.fileKey)Files.delete(stage.toPath())
    }
    fun abort(command: HukoriStorageAbort) = owned(command.taskId) {
        val lease = read(command.taskId) ?: return@owned
        require(if(command.token.isNotBlank())lease.token==command.token
            else command.requestDigest.isNotBlank() && lease.requestDigest==command.requestDigest) { "无法核对暂存文件归属" }
        val actual = if (lease.destination.storage == HukoriDownloadStorage.DIRECTORY) publisher.recover(lease) else recoverDocument(lease)
        if (!actual.published) {
            val stage = HukoriDirectoryPublisher.stageForAbort(actual)
            if (stage != null) HukoriOwnedFiles.channel(stage, true, actual.fileKey).use { opened ->
                val channel = opened.channel
                val lock = try { channel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
                if (lock == null) throw HukoriNetworkException("STORAGE_BUSY", "旧传输仍在使用暂存文件，未删除")
                lock.use {
                    if (actual.destination.storage == HukoriDownloadStorage.DIRECTORY) publisher.abort(actual)
                    else if (actual.phase == HukoriPublicationPhase.SAF_COPY && actual.documentUri != null)
                        check(DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(actual.documentUri)))
                    Files.delete(stage.toPath())
                }
            }
        }
        // Cancellation/forget never deletes a published user file.
        store.remove("lease", command.taskId)
    }
}

/** The received descriptor is the authority; never reopen /proc/self/fd under a different UID. */
class HukoriDescriptorTarget(private val descriptor: ParcelFileDescriptor) : HukoriRandomAccessTarget {
    private val output = java.io.FileOutputStream(descriptor.fileDescriptor)
    private val channel = output.channel
    private val lock = try {
        channel.tryLock() ?: throw HukoriNetworkException("STORAGE_BUSY", "暂存文件仍有旧传输")
    } catch (error: Throwable) {
        runCatching { output.close() }; runCatching { descriptor.close() }
        if (error is java.nio.channels.OverlappingFileLockException) throw HukoriNetworkException("STORAGE_BUSY", "暂存文件仍有旧传输")
        throw error
    }
    override fun size() = channel.size()
    override fun truncate(length: Long) { channel.truncate(length) }
    override fun write(offset: Long, bytes: ByteArray, count: Int) {
        val buffer = ByteBuffer.wrap(bytes, 0, count); var position = offset
        while (buffer.hasRemaining()) { val n = channel.write(buffer, position); if (n <= 0) throw java.io.IOException("No write progress"); position += n }
    }
    override fun read(offset: Long, bytes: ByteArray) = android.system.Os.pread(descriptor.fileDescriptor, bytes, 0, bytes.size, offset)
    override fun force() { channel.force(true) }
    override fun close() { try { lock.release() } finally { try { output.close() } finally { descriptor.close() } } }
}
