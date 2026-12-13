package com.hewei.hukori.data

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GestureImportResourcesTest {
    private fun preview(file: File) = ImportPreview("test", emptyList(), gestures = listOf(GestureResource(
        GestureMetadata("a", "测试", "0".repeat(64), 1, 0, 1, 1, 1, GestureGeometry(100, 200, 0), 0), file)))
    @Test fun closingAPreviewDoesNotDeleteFilesStillBorrowedByAnImport() {
        val file = File.createTempFile("hukori-import-lifetime-", ".hkg")
        val resources = GestureImportResources(preview(file))
        val first = resources.acquire(); val second = resources.acquire()
        resources.close(); resources.close(); assertTrue(file.exists())
        first.close(); first.close(); assertTrue(file.exists())
        second.close(); assertFalse(file.exists())
        assertThrows(IllegalStateException::class.java) { resources.acquire() }
    }
    @Test fun cancelledReadCleansTheUnpublishedPreviewAfterIoActuallyExits() = runBlocking {
        val created = CountDownLatch(1); val release = CountDownLatch(1)
        val file = File.createTempFile("hukori-import-cancel-", ".hkg")
        try {
            val task = launch(Dispatchers.Default) {
                loadGesturePreview { created.countDown(); check(release.await(3, TimeUnit.SECONDS)); preview(file) }
            }
            assertTrue(created.await(3, TimeUnit.SECONDS)); task.cancel(); assertTrue(file.exists())
            release.countDown(); task.join(); assertFalse(file.exists())
        } finally { release.countDown(); file.delete() }
    }
}
