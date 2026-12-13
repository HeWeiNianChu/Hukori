package com.hewei.hukori.hook

import java.io.File
import java.util.zip.ZipFile

/** Installed resource splits need not have a DexFile in the actual loader. Keep them in the
 * resolver input identity, but never admit an unobserved code split as a loaded source. */
internal object HukoriFloatingSources {
    private val codeEntry = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")

    fun inputs(loadedPaths: Collection<String>, installedPaths: List<String>): List<File> {
        require(loadedPaths.isNotEmpty() && loadedPaths.size <= 128)
        require(installedPaths.isNotEmpty() && installedPaths.size <= 32)
        val loaded = loadedPaths.map { File(it).canonicalFile }
        val installed = installedPaths.map { File(it).canonicalFile }
        require(loaded.distinct().size == loaded.size && installed.distinct().size == installed.size) {
            "SystemUI 安装来源重复"
        }
        val resources = installed.filter { it !in loaded }
        resources.forEach { file ->
            require(file.extension == "apk" && file.isFile) { "SystemUI 安装来源与加载器不匹配" }
            ZipFile(file).use { zip ->
                require(zip.size() <= 65_536) { "SystemUI 资源包超过核对预算" }
                require(zip.entries().asSequence().none { codeEntry.matches(it.name) }) {
                    "SystemUI 代码来源未被实际加载器加载"
                }
            }
        }
        require(installed.any { it in loaded }) { "SystemUI 安装来源与加载器不匹配" }
        return (loaded + resources).also { require(it.size <= 128) }
    }
}
