package com.hewei.hukori.network

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException

/** Identity belongs to the open file, never just to the pathname checked before open(). */
internal class HukoriOwnedChannel(
    val channel: FileChannel,
    val fileKey: String,
    private val owner: Closeable = channel,
) : Closeable {
    override fun close() = owner.close()
}

internal fun interface HukoriFileChannelOpener {
    /** No truncation or user-data I/O is permitted here; fileKey must describe this channel. */
    fun open(file: File, writable: Boolean, createNew: Boolean): HukoriOwnedChannel
}

internal object HukoriOwnedFiles {
    data class Descriptor(val descriptor: ParcelFileDescriptor, val fileKey: String)

    // A project-owned format, not an implementation-specific BasicFileAttributes.fileKey string.
    fun identity(device: Long, inode: Long) = "hukori-unix:$device:$inode"

    fun key(file: File): String? = try {
        val attrs = Files.readAttributes(file.toPath(), "unix:dev,ino,isRegularFile", LinkOption.NOFOLLOW_LINKS)
        if (attrs["isRegularFile"] == true)
            identity((attrs.getValue("dev") as Number).toLong(), (attrs.getValue("ino") as Number).toLong())
        else null
    } catch (_: NoSuchFileException) { null }

    /** Close on *every* failed check, including attribute-read failures, before any data I/O. */
    internal fun <T : Closeable> checked(
        resource: T,
        openedKey: String,
        expectedKey: String?,
        pathKey: () -> String?,
        mismatch: () -> Nothing = ::changed,
    ): T = try {
        if (openedKey.isBlank() || (expectedKey != null && openedKey != expectedKey)) mismatch()
        if (pathKey() != openedKey) mismatch()
        resource
    } catch (error: Throwable) {
        try { resource.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
        throw error
    }

    fun descriptor(file: File, writable: Boolean, createNew: Boolean = false, expectedKey: String? = null): Descriptor {
        val opened = rawDescriptor(file, writable, createNew)
        checked(opened.descriptor, opened.fileKey, expectedKey, { key(file) })
        return opened
    }

    private fun rawDescriptor(file: File, writable: Boolean, createNew: Boolean): Descriptor {
        require(!createNew || writable)
        var flags = (if (writable) OsConstants.O_RDWR else OsConstants.O_RDONLY) or
            OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
        // This constant was not part of the public API 26 SDK; preserve installation support.
        // Older ParcelFileDescriptor.dup also has legacy (non-CLOEXEC) duplication semantics.
        if (Build.VERSION.SDK_INT >= 27) flags = flags or OsConstants.O_CLOEXEC
        if (createNew) flags = flags or OsConstants.O_CREAT or OsConstants.O_EXCL
        // O_NONBLOCK prevents a swapped FIFO from hanging open; fstat then rejects non-files.
        // No O_TRUNC: neither resume nor publication may alter an inode before ownership checks.
        val raw = try { Os.open(file.path, flags, 0x180 /* owner read/write: 0600 */) }
        catch (error: ErrnoException) {
            if (error.errno == OsConstants.EEXIST) throw FileAlreadyExistsException(file.path)
            throw FileSystemException(file.path, null, error.message).apply { initCause(error) }
        }
        var parcel: ParcelFileDescriptor? = null
        try {
            val fileKey = Closeable { Os.close(raw) }.use {
                val stat = Os.fstat(raw)
                if (!OsConstants.S_ISREG(stat.st_mode)) changed()
                val fileKey = identity(stat.st_dev, stat.st_ino)
                parcel = ParcelFileDescriptor.dup(raw)
                fileKey
            }
            return Descriptor(requireNotNull(parcel), fileKey)
        } catch (error: Throwable) {
            try { parcel?.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            throw error
        }
    }

    val channelOpener = HukoriFileChannelOpener { file, writable, createNew ->
        val opened = rawDescriptor(file, writable, createNew)
        try {
            if (writable) {
                val stream = ParcelFileDescriptor.AutoCloseOutputStream(opened.descriptor)
                HukoriOwnedChannel(stream.channel, opened.fileKey, stream)
            } else {
                val stream = ParcelFileDescriptor.AutoCloseInputStream(opened.descriptor)
                HukoriOwnedChannel(stream.channel, opened.fileKey, stream)
            }
        } catch (error: Throwable) {
            try { opened.descriptor.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            throw error
        }
    }

    fun channel(
        file: File,
        writable: Boolean,
        expectedKey: String?,
        createNew: Boolean = false,
        opener: HukoriFileChannelOpener = channelOpener,
        mismatch: () -> Nothing = ::changed,
    ): HukoriOwnedChannel {
        val opened = opener.open(file, writable, createNew)
        return checked(opened, opened.fileKey, expectedKey, { key(file) }, mismatch)
    }

    private fun changed(): Nothing = throw HukoriNetworkException("STORAGE_IDENTITY", "已打开的文件身份不属于此任务，未读取或覆盖文件")
}
