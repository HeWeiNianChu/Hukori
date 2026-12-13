package com.hewei.hukori.network

import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.*

/** Race-free host fixtures only; production always gets channel identity through Android fstat. */
internal val hukoriHostFileChannels = HukoriFileChannelOpener { file, writable, create ->
    val options = mutableSetOf<OpenOption>(LinkOption.NOFOLLOW_LINKS, StandardOpenOption.READ)
    if (writable) options += StandardOpenOption.WRITE
    if (create) options += StandardOpenOption.CREATE_NEW
    val channel = FileChannel.open(file.toPath(), options)
    try { HukoriOwnedChannel(channel, requireNotNull(HukoriOwnedFiles.key(file))) }
    catch (error: Throwable) { channel.close(); throw error }
}

class HukoriOwnedFilesTest {
    private class Resource(private val closeError: Throwable? = null) : Closeable {
        var closed = 0
        override fun close() { closed++; closeError?.let { throw it } }
    }

    @Test fun aPathRestoredAfterOpeningTheWrongInodeCannotAuthorizeThatDescriptor() {
        val resource = Resource()
        var pathReads = 0
        val error = assertThrows(HukoriNetworkException::class.java) {
            HukoriOwnedFiles.checked(resource, "replacement", "owned", { pathReads++; "owned" })
        }
        assertEquals("STORAGE_IDENTITY", error.code)
        assertEquals(1, resource.closed)
        assertEquals(0, pathReads) // The FD itself failed; more pathname checks cannot repair it.
    }

    @Test fun pathReplacementAfterOpeningTheCorrectInodeClosesItWithoutPublishing() {
        val resource = Resource()
        assertThrows(HukoriNetworkException::class.java) {
            HukoriOwnedFiles.checked(resource, "owned", "owned", { "replacement" })
        }
        assertEquals(1, resource.closed)
    }

    @Test fun newCreationUsesDescriptorIdentityAndNeverAdoptsAReplacementPath() {
        val resource = Resource()
        assertThrows(HukoriNetworkException::class.java) {
            HukoriOwnedFiles.checked(resource, "created", null, { "replacement" })
        }
        assertEquals(1, resource.closed)
    }

    @Test fun successfulOpenTransfersOwnershipWithoutClosingTheResource() {
        for (expected in listOf(null, "owned")) {
            val resource = Resource()
            assertSame(resource, HukoriOwnedFiles.checked(resource, "owned", expected, { "owned" }))
            assertEquals(0, resource.closed)
            resource.close()
            assertEquals(1, resource.closed)
        }
    }

    @Test fun attributeFailureClosesResourceAndPreservesBothErrors() {
        val failure = IOException("attribute read")
        val close = IOException("close failure")
        val resource = Resource(close)
        assertSame(failure, assertThrows(IOException::class.java) {
            HukoriOwnedFiles.checked(resource, "owned", "owned", { throw failure })
        })
        assertEquals(1, resource.closed)
        assertArrayEquals(arrayOf(close), failure.suppressed)
    }

    @Test fun absentOrNonregularIdentityIsRejectedAndCloseFailureDoesNotHideRejection() {
        val close = IOException("close failure")
        val resource = Resource(close)
        val failure = assertThrows(HukoriNetworkException::class.java) {
            HukoriOwnedFiles.checked(resource, "", null, { null })
        }
        assertEquals("STORAGE_IDENTITY", failure.code)
        assertEquals(1, resource.closed)
        assertArrayEquals(arrayOf(close), failure.suppressed)
    }

    @Test fun fileIdentityIsNumericStableAndDoesNotFollowSymlinks() {
        val directory = Files.createTempDirectory("hukori-owned-fd")
        try {
            val file = Files.writeString(directory.resolve("owned"), "data").toFile()
            val attrs = Files.readAttributes(file.toPath(), "unix:dev,ino", LinkOption.NOFOLLOW_LINKS)
            assertEquals(HukoriOwnedFiles.identity((attrs["dev"] as Number).toLong(), (attrs["ino"] as Number).toLong()), HukoriOwnedFiles.key(file))
            assertNull(HukoriOwnedFiles.key(directory.toFile()))
            assertNull(HukoriOwnedFiles.key(directory.resolve("missing").toFile()))
            val link = Files.createSymbolicLink(directory.resolve("alias"), file.toPath())
            assertNull(HukoriOwnedFiles.key(link.toFile()))
            assertEquals("hukori-unix:${Long.MIN_VALUE}:${Long.MAX_VALUE}", HukoriOwnedFiles.identity(Long.MIN_VALUE, Long.MAX_VALUE))
        } finally { directory.toFile().deleteRecursively() }
    }
}
