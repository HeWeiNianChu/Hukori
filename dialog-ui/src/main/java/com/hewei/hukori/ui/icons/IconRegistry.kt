package com.hewei.hukori.ui.icons

import androidx.compose.ui.graphics.vector.ImageVector
import com.hewei.hukori.artwork.legacy.MiuixIcons
import com.hewei.hukori.artwork.legacy.extended.*

data class IconEntry(val id: String, val name: String, val family: String, val vector: () -> ImageVector)
object IconRegistry {
    private val miuix by lazy { miuix0() + miuix1() + miuix2() + glassIcons() }
    val entries: List<IconEntry> by lazy { miuix + AssetIcons.entries("material") + AssetIcons.entries("tabler") }
    private val index by lazy { miuix.associateBy { it.id } }
    // Upstream corrected spelling; old persisted IDs continue to resolve without data rewriting.
    private fun canonical(id: String) = when (id) {
        "miuix-glass:CeditSelection" -> "miuix-glass:EditSelection"
        "miuix-glass:XiaominListen" -> "miuix-glass:XiaomiListen"
        else -> id
    }
    fun resolve(id: String): ImageVector = when(id) {
        "android-fill" -> AssetIcons.vector("tabler","brand-android")
        "apple-line" -> AssetIcons.vector("tabler","brand-apple")
        "windows-fill" -> AssetIcons.vector("tabler","brand-windows")
        "google-fill" -> AssetIcons.vector("tabler","brand-google")
        "ubuntu-fill" -> AssetIcons.vector("tabler","brand-ubuntu")
        "bolt" -> MiuixIcons.Play; "link" -> MiuixIcons.Link; "clock" -> MiuixIcons.Recent
        "layers" -> MiuixIcons.Layers; "code" -> AssetIcons.vector("material", "Code")
        else -> if(id.startsWith("material:") || id.startsWith("tabler:")) AssetIcons.vector(id.substringBefore(':'),id.substringAfter(':')) else index[canonical(id)]?.vector?.invoke() ?: MiuixIcons.Layers
    }
}
