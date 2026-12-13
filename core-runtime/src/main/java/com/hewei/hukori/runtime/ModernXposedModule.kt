package com.hewei.hukori.runtime

import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

/** Reads metadata only; never loads module code or retains an APK descriptor. */
object ModernXposedModule {
    fun contains(apk: File): Boolean = ZipFile(apk).use { zip ->
        val entry = zip.getEntry("META-INF/xposed/module.prop") ?: return@use false
        if (entry.isDirectory || entry.size !in 1..16384) return@use false
        val bytes = zip.getInputStream(entry).use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (output.size() <= 16384) {
                val count = input.read(buffer, 0, minOf(buffer.size, 16385 - output.size()))
                if (count < 0) break
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        if (bytes.size > 16384) return@use false
        val properties = try { Properties().apply { bytes.inputStream().use(::load) } }
            catch (_: IllegalArgumentException) { return@use false }
        val minimum = properties.getProperty("minApiVersion")?.toIntOrNull() ?: return@use false
        val target = properties.getProperty("targetApiVersion")?.toIntOrNull() ?: return@use false
        minimum > 0 && target >= minimum
    }
}
