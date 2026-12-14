package com.hewei.hukori.hook

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ClipboardHistoryImagesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun importedImageSurvivesSourceRemovalAndCollectionKeepsOnlyReferencedPairs() {
        val source = temporary.newFile("source.png")
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888)
        try { source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        val directory = temporary.newFolder("blobs")
        val images = ClipboardHistoryImages(RuntimeEnvironment.getApplication(), directory)
        val first = images.import(source.path)
        val second = images.import(source.path)
        assertEquals(first.name, second.name)
        assertTrue(source.delete())
        assertEquals(2, directory.listFiles()!!.size)
        images.collect(setOf(first.name))
        ParcelFileDescriptor.AutoCloseInputStream(images.open(first.name, true)).use {
            val thumb = android.graphics.BitmapFactory.decodeStream(it)!!
            try { assertTrue(thumb.width <= 160 && thumb.height <= 160) } finally { thumb.recycle() }
        }
        assertTrue(java.io.File(images.path(first.name)).isFile)
        images.collect(emptySet())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun invalidInputAndPathTraversalCannotCreateOrReadHistoryFiles() {
        val source = temporary.newFile("not-an-image")
        source.writeText("invalid")
        val directory = temporary.newFolder("blobs")
        val images = ClipboardHistoryImages(RuntimeEnvironment.getApplication(), directory)
        assertThrows(IllegalArgumentException::class.java) { images.import(source.path) }
        assertThrows(IllegalArgumentException::class.java) { images.open("../outside", false) }
        assertTrue(directory.listFiles()!!.isEmpty())
    }
}
