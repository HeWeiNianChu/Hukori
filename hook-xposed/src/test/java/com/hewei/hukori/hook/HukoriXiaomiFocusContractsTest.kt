package com.hewei.hukori.hook

import com.hewei.hukori.discovery.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HukoriXiaomiFocusContractsTest {
    private fun source(root:File,name:String)=File(root,name).apply {
        ZipOutputStream(outputStream()).use { zip->zip.putNextEntry(ZipEntry("classes.dex"));zip.write("dex\n039\u0000".toByteArray()+ByteArray(104)) }
    }
    private fun descriptor(q:SystemMethodQuery)=SystemMethodDescriptor(q.declaringClass,q.name,q.parameters.single(),q.returnType)
    @Test fun completeReceiverChainRequiredAndSourceAmbiguitySurvives() {
        val root=Files.createTempDirectory("hukori-focus-contract").toFile()
        try {
            val source=source(root,"base.apk")
            val complete=SystemDexResolver(File(root,"complete")) { _,q->listOf(descriptor(q)) }
            assertTrue(HukoriXiaomiFocusContracts.inspect(complete,listOf(source),"installed-plugin"))
            val missing=SystemDexResolver(File(root,"missing")) { _,q->if(q.name=="updateBundle")emptyList() else listOf(descriptor(q)) }
            assertFalse(HukoriXiaomiFocusContracts.inspect(missing,listOf(source),"installed-plugin"))
            val malformed=SystemDexResolver(File(root,"false-absence")) { _,q->error("method_not_found：${q.id}") }
            assertThrows(IllegalStateException::class.java) {
                HukoriXiaomiFocusContracts.inspect(malformed,listOf(source),"installed-plugin")
            }
            val duplicate=source(root,"split.apk")
            assertTrue(assertThrows(IllegalStateException::class.java) {
                HukoriXiaomiFocusContracts.inspect(complete,listOf(source,duplicate),"installed-plugin")
            }.message!!.startsWith("ambiguous_method"))
            val failed=SystemDexResolver(File(root,"failed")) { _,_->error("scan-failed") }
            assertEquals("scan-failed",assertThrows(IllegalStateException::class.java) {
                HukoriXiaomiFocusContracts.inspect(failed,listOf(source),"installed-plugin")
            }.message)
        } finally { root.deleteRecursively() }
    }
}
