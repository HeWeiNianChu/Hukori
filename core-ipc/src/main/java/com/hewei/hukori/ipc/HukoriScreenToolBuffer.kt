package com.hewei.hukori.ipc

import android.annotation.TargetApi
import android.os.BadParcelableException
import android.os.Build
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.SharedMemory
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Owned, bounded FD payload. API26 writers are allocated by the app, not in system_server's cache. */
class HukoriScreenToolBuffer private constructor(
    val size: Int,
    private var shared: Parcelable?,
    private var reader: ParcelFileDescriptor?,
    private var writer: ParcelFileDescriptor?,
    mutable: Boolean,
) : Parcelable, Closeable {
    private val lock = Any()
    private var active = false
    private var closed = false
    var isMutable: Boolean = mutable
        private set

    init { require(size in 1..MAX_BYTES) { "工具缓冲区超过预算" } }
    private val charge = budget.reserve(size)
    fun interface Read { fun at(offset: Int, bytes: ByteArray, count: Int) }
    fun interface Write { fun at(offset: Int, bytes: ByteArray, count: Int) }

    private inline fun <T> access(write: Boolean, block: () -> T): T {
        synchronized(lock) {
            check(!closed && !active) { "工具缓冲区已关闭或仍在使用" }
            check(isMutable == write) { if (write) "工具缓冲区已封存" else "不能读取尚未封存的工具缓冲区" }
            active = true
        }
        return try { block() } finally { synchronized(lock) { active = false } }
    }
    private fun checkRange(offset: Int, bytes: ByteArray, count: Int) {
        require(offset >= 0 && count in 0..bytes.size && offset.toLong() + count <= size)
    }
    private fun checkFile(fd: ParcelFileDescriptor) {
        val stat = Os.fstat(fd.fileDescriptor)
        require(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 0L && stat.st_size == size.toLong()) { "工具缓冲区描述符或长度不匹配" }
    }
    fun <T> read(block: (Read) -> T): T = access(false) {
        if (shared != null) {
            check(Build.VERSION.SDK_INT >= 27)
            Api27.read(requireNotNull(shared), size) { buffer ->
                block(Read { offset, bytes, count -> checkRange(offset, bytes, count); buffer.position(offset); buffer.get(bytes, 0, count) })
            }
        } else {
            val fd = requireNotNull(reader); checkFile(fd)
            block(Read { offset, bytes, count ->
                checkRange(offset, bytes, count)
                var got = 0
                while (got < count) {
                    val n = Os.pread(fd.fileDescriptor, bytes, got, count - got, offset.toLong() + got)
                    check(n > 0) { "工具缓冲区数据不完整" }; got += n
                }
            })
        }
    }
    fun <T> write(block: (Write) -> T): T = access(true) {
        if (shared != null) {
            check(Build.VERSION.SDK_INT >= 27)
            Api27.write(requireNotNull(shared), size) { buffer ->
                block(Write { offset, bytes, count -> checkRange(offset, bytes, count); buffer.position(offset); buffer.put(bytes, 0, count) })
            }
        } else {
            val fd = requireNotNull(writer); checkFile(fd)
            block(Write { offset, bytes, count ->
                checkRange(offset, bytes, count)
                var done = 0
                while (done < count) {
                    val n = Os.pwrite(fd.fileDescriptor, bytes, done, count - done, offset.toLong() + done)
                    check(n > 0) { "工具缓冲区写入不完整" }; done += n
                }
            })
        }
    }
    /** Called only after all writes/maps returned. Failed sealing keeps the writable owner for cleanup. */
    fun seal() = synchronized(lock) {
        check(!closed && !active)
        if (isMutable) {
            if (shared != null) { check(Build.VERSION.SDK_INT >= 27); Api27.seal(requireNotNull(shared)) }
            else { writer?.close(); writer = null }
            isMutable = false
        }
    }
    fun utf8(maxBytes: Int): String {
        require(size <= maxBytes)
        return read { source ->
            val bytes = ByteArray(size); source.at(0, bytes, bytes.size)
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        }
    }
    fun duplicate(): HukoriScreenToolBuffer {
        val parcel = Parcel.obtain()
        return try { writeToParcel(parcel, 0); parcel.setDataPosition(0); CREATOR.createFromParcel(parcel) }
        finally { parcel.recycle() }
    }
    override fun close() = synchronized(lock) {
        if (closed) return@synchronized
        check(!active) { "工具缓冲区仍有在途读写，必须保留 owner" }
        var failure: Throwable? = null
        try { writer?.close(); writer = null } catch (error: Throwable) { failure = error }
        try { reader?.close(); reader = null } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        try { (shared as? Closeable)?.close(); shared = null } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        if (failure != null) throw failure
        charge.close()
        closed = true
    }
    override fun describeContents() = Parcelable.CONTENTS_FILE_DESCRIPTOR
    override fun writeToParcel(dest: Parcel, flags: Int) = synchronized(lock) {
        check(!closed && !active)
        dest.writeInt(if (shared != null) 1 else 2)
        dest.writeInt(size)
        dest.writeInt(if (isMutable) 1 else 0)
        if (shared != null) requireNotNull(shared).writeToParcel(dest, 0)
        else {
            requireNotNull(reader).writeToParcel(dest, 0)
            if (isMutable) requireNotNull(writer).writeToParcel(dest, 0)
        }
    }
    companion object {
        private val budget = HukoriScreenToolBufferBudget(128L * 1024 * 1024)
        val retainedBytes: Long get() = budget.retained
        const val MAX_BYTES = 64 * 1024 * 1024
        fun allocate(size: Int, privateDirectory: () -> File): HukoriScreenToolBuffer {
            require(size in 1..MAX_BYTES)
            return if (Build.VERSION.SDK_INT >= 27) Api27.allocate(size) else allocateFile(size, privateDirectory())
        }
        /** Service-side route also works on API26 and supplies both FDs before unlinking the file. */
        fun allocateFile(size: Int, privateDirectory: File): HukoriScreenToolBuffer {
            require(size in 1..MAX_BYTES)
            val file = File.createTempFile("hukori-tool-buffer-", ".raw", privateDirectory)
            var read: ParcelFileDescriptor? = null; var write: ParcelFileDescriptor? = null
            try {
                write = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
                Os.ftruncate(write.fileDescriptor, size.toLong())
                read = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                check(file.delete()) { "不能取消工具临时文件的目录链接" }
                return HukoriScreenToolBuffer(size, null, read, write, true).also { read = null; write = null }
            } finally {
                try { read?.close() } finally { try { write?.close() } finally { if (file.exists()) check(file.delete()) } }
            }
        }
        fun pack(bytes: ByteArray, privateDirectory: () -> File): HukoriScreenToolBuffer {
            val result = allocate(bytes.size, privateDirectory)
            try { result.write { it.at(0, bytes, bytes.size) }; result.seal(); return result }
            catch (error: Throwable) { try { result.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }; throw error }
        }
        @JvmField val CREATOR = object : Parcelable.Creator<HukoriScreenToolBuffer> {
            override fun createFromParcel(source: Parcel): HukoriScreenToolBuffer {
                var shared: Parcelable? = null; var read: ParcelFileDescriptor? = null; var write: ParcelFileDescriptor? = null
                try {
                    val kind = source.readInt(); val size = source.readInt(); val mutable = source.readInt()
                    require(size in 1..MAX_BYTES && mutable in 0..1)
                    when (kind) {
                        1 -> { require(Build.VERSION.SDK_INT >= 27); shared = Api27.parcel(source) }
                        2 -> { read = ParcelFileDescriptor.CREATOR.createFromParcel(source); if (mutable == 1) write = ParcelFileDescriptor.CREATOR.createFromParcel(source) }
                        else -> error("未知工具缓冲区类型")
                    }
                    return HukoriScreenToolBuffer(size, shared, read, write, mutable == 1)
                } catch (error: Throwable) {
                    listOfNotNull(write, read, shared as? Closeable).forEach { try { it.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) } }
                    throw BadParcelableException("无效工具缓冲区").apply { initCause(error) }
                }
            }
            override fun newArray(size: Int) = arrayOfNulls<HukoriScreenToolBuffer>(size)
        }
    }
    @TargetApi(27) private object Api27 {
        fun allocate(size: Int): HukoriScreenToolBuffer {
            val memory = SharedMemory.create("hukori-tool-buffer", size)
            try { return HukoriScreenToolBuffer(size, memory, null, null, true) }
            catch (error: Throwable) { try { memory.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }; throw error }
        }
        fun parcel(source: Parcel): SharedMemory = SharedMemory.CREATOR.createFromParcel(source)
        fun seal(value: Parcelable) { check((value as SharedMemory).setProtect(OsConstants.PROT_READ)) { "不能封存工具共享内存" } }
        fun <T> read(value: Parcelable, size: Int, block: (ByteBuffer) -> T): T {
            val memory = value as SharedMemory; require(memory.size == size); seal(memory)
            val mapping = memory.mapReadOnly()
            return try { block(mapping) } finally { SharedMemory.unmap(mapping) }
        }
        fun <T> write(value: Parcelable, size: Int, block: (ByteBuffer) -> T): T {
            val memory = value as SharedMemory; require(memory.size == size)
            val mapping = memory.mapReadWrite()
            return try { block(mapping) } finally { SharedMemory.unmap(mapping) }
        }
    }
}
