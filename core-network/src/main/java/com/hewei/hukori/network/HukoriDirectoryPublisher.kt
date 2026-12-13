package com.hewei.hukori.network

import com.hewei.hukori.model.HukoriDownloadCollision
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.*
import java.util.concurrent.CancellationException

/** Saving-UID file publication, with a durable intent before every externally visible step. */
internal class HukoriDirectoryPublisher(
    private val save: (HukoriStorageLease) -> Unit,
    private val channels: HukoriFileChannelOpener = HukoriOwnedFiles.channelOpener,
    private val link: (Path, Path) -> Unit = { target, source -> Files.createLink(target, source); Unit },
) {
    fun recover(lease: HukoriStorageLease): HukoriStorageLease {
        if (lease.published) {
            val stage=File(lease.stage)
            if(stage.exists() && key(stage)==lease.fileKey)Files.delete(stage.toPath())
            return lease
        }
        if(lease.proposedPath == null)return lease
        val final = File(lease.proposedPath)
        if (lease.phase in setOf(HukoriPublicationPhase.DIRECTORY_LINK, HukoriPublicationPhase.DIRECTORY_RENAME)) {
            if (key(final) == lease.fileKey && lease.fileKey.isNotBlank() && final.length() == lease.size) {
                // The link may have succeeded before the staging name was removed. Never reopen
                // that inode for another transfer: it is already the user's published file.
                return published(lease, final)
            }
            if (!File(lease.stage).exists()) unknown()
        }
        if (lease.phase == HukoriPublicationPhase.DIRECTORY_CREATE && final.exists()) unknown()
        if (lease.phase == HukoriPublicationPhase.DIRECTORY_COPY && key(final) != lease.publishedFileKey) unknown()
        return lease
    }

    fun commit(original: HukoriStorageLease, cancelled: () -> Boolean): HukoriStorageLease {
        var lease = recover(original)
        if (lease.published) return lease
        val stage = verifyStage(lease)
        if (lease.phase == HukoriPublicationPhase.DIRECTORY_COPY)
            return copy(lease, stage, File(requireNotNull(lease.proposedPath)), false, cancelled)
        var index = 0
        while (true) {
            if (cancelled()) throw CancellationException()
            val target = File(stage.parentFile, candidate(lease.destination.fileName, index))
            val collision = lease.destination.collision
            if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (collision == HukoriDownloadCollision.ERROR) throw HukoriNetworkException("FILE_EXISTS", "目标文件已存在")
                if (collision == HukoriDownloadCollision.RENAME) { if (++index > 9999) throw HukoriNetworkException("FILE_EXISTS", "无法生成空闲文件名"); continue }
                if (Files.isSymbolicLink(target.toPath()) || target.isDirectory) throw HukoriNetworkException("DIRECTORY_PERMISSION", "不能覆盖符号链接或目录")
            }
            lease = lease.copy(proposedPath = target.absolutePath, phase = if (collision == HukoriDownloadCollision.OVERWRITE)
                HukoriPublicationPhase.DIRECTORY_RENAME else HukoriPublicationPhase.DIRECTORY_LINK)
            save(lease)
            try {
                if (collision == HukoriDownloadCollision.OVERWRITE) {
                    // Both names are in the same directory. Never copy over someone else's file.
                    Files.move(stage.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    return published(lease, target)
                }
                try {
                    link(target.toPath(), stage.toPath())
                } catch (exists: FileAlreadyExistsException) { throw exists }
                catch (error: Exception) {
                    // A link call whose result is uncertain must be reconciled, not overwritten.
                    if (key(target) == lease.fileKey && lease.fileKey.isNotBlank()) return published(lease, target)
                    if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) throw FileAlreadyExistsException(target.path)
                    if (error !is FileSystemException && error !is UnsupportedOperationException) throw error
                    // Emulated/FUSE storage often cannot hard-link. CREATE_NEW cannot claim
                    // an existing name; FD identity still needs checking before any write.
                    // This fallback is explicitly non-atomic visibility.
                    lease = lease.copy(phase = HukoriPublicationPhase.DIRECTORY_CREATE, atomicPublication = false)
                    save(lease)
                    return copy(lease, stage, target, true, cancelled)
                }
                return published(lease, target)
            } catch (exists: FileAlreadyExistsException) {
                if (collision != HukoriDownloadCollision.RENAME) throw HukoriNetworkException("FILE_EXISTS", "目标文件已存在")
                if (++index > 9999) throw HukoriNetworkException("FILE_EXISTS", "无法生成空闲文件名")
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw HukoriNetworkException("ATOMIC_REPLACE_UNAVAILABLE", "当前文件系统不支持原子覆盖，请改用自动改名")
            }
        }
    }

    private fun copy(initial: HukoriStorageLease, stage: File, target: File, create: Boolean, cancelled: () -> Boolean): HukoriStorageLease {
        var lease = initial
        val expected = if (create) null else lease.publishedFileKey ?: unknown()
        HukoriOwnedFiles.channel(target, true, expected, create, channels, ::unknown).use { opened ->
            val output = opened.channel
            val ownership = opened.fileKey
            lease = lease.copy(phase = HukoriPublicationPhase.DIRECTORY_COPY, publishedFileKey = ownership)
            save(lease)
            val lock = try { output.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
            if (lock == null) throw HukoriNetworkException("STORAGE_BUSY", "目标文件仍被旧任务使用")
            lock.use {
                if (cancelled()) throw CancellationException()
                // Only this recorded, exclusively created task-owned file can be rewritten.
                if (key(target) != lease.publishedFileKey) unknown()
                output.truncate(0)
                HukoriOwnedFiles.channel(stage, false, lease.fileKey, opener = channels).use { source ->
                    val input = source.channel
                    val buffer = ByteBuffer.allocateDirect(64 * 1024)
                    while (true) {
                        if (cancelled()) throw CancellationException()
                        buffer.clear()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) throw HukoriNetworkException("STORAGE_IO", "暂存文件读取没有进展")
                        buffer.flip()
                        while (buffer.hasRemaining()) if (output.write(buffer) <= 0) throw HukoriNetworkException("STORAGE_IO", "发布文件写入没有进展")
                    }
                }
                output.force(true)
                if (output.size() != lease.size || key(target) != lease.publishedFileKey) unknown()
            }
        }
        return published(lease, target)
    }

    private fun published(lease: HukoriStorageLease, target: File): HukoriStorageLease {
        val expected = if (lease.phase == HukoriPublicationPhase.DIRECTORY_COPY) lease.publishedFileKey else lease.fileKey
        if (expected.isNullOrBlank() || key(target) != expected || target.length() != lease.size) unknown()
        val saved = lease.copy(phase = HukoriPublicationPhase.PUBLISHED, published = true, path = target.absolutePath,
            uri = target.toURI().toASCIIString())
        save(saved) // A failure here leaves an intent that open() can reconcile by inode.
        val stage = File(lease.stage)
        if (stage.exists() && key(stage) == lease.fileKey) Files.delete(stage.toPath())
        return saved
    }
    fun abort(lease: HukoriStorageLease) {
        if (recover(lease).published) return
        if (lease.phase == HukoriPublicationPhase.DIRECTORY_COPY && lease.proposedPath != null) {
            val target = File(lease.proposedPath)
            if (key(target) != lease.publishedFileKey) unknown()
            Files.delete(target.toPath())
        }
    }
    companion object {
        fun candidate(name: String, index: Int): String {
            if (index == 0) return name
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            return name.substring(0, dot) + " ($index)" + name.substring(dot)
        }
        fun key(file: File): String? = HukoriOwnedFiles.key(file)
        fun stageForAbort(lease: HukoriStorageLease): File? {
            // Only a lease that never began publication can lose its metadata without
            // examining an output. A missing cache file is not a publication receipt.
            val beforePublication = !lease.published && lease.fileKey.isNotBlank() &&
                (lease.phase == HukoriPublicationPhase.STAGING || lease.phase == HukoriPublicationPhase.READY) &&
                lease.proposedPath == null && lease.proposedName == null && lease.path == null &&
                lease.uri == null && lease.documentUri == null && lease.publishedFileKey == null
            if (beforePublication) {
                try {
                    // Unlike exists()/key(), this distinguishes definite absence from
                    // an unreadable path or a dangling symlink. Never delete by this check.
                    Files.readAttributes(File(lease.stage).toPath(),
                        java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: NoSuchFileException) {
                    return null
                }
            }
            return verifyStage(lease)
        }

        fun verifyStage(lease: HukoriStorageLease): File {
            val file = File(lease.stage)
            if (lease.fileKey.isBlank() || key(file) != lease.fileKey) throw HukoriNetworkException("STORAGE_IDENTITY", "暂存文件身份发生变化，未覆盖文件")
            return file
        }
        fun unknown(): Nothing = throw HukoriNetworkException("PUBLICATION_UNKNOWN", "上次文件发布结果无法安全确认；请核对目标目录，未重新发布或覆盖文件")
    }
}
