package com.hewei.hukori.data

import com.hewei.hukori.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object CommandClipboard {
    private var images: ImageAssetStore? = null
    private val history=NodeClipboard()
    private val mutableEntries=MutableStateFlow<List<ClipboardEntry>>(emptyList())
    val entries=mutableEntries.asStateFlow()
    @Synchronized internal fun bindImages(store: ImageAssetStore) { images=store;retainImages() }
    private fun retainImages() { images?.working("clipboard",entries.value.flatMap { WallpaperAction.referencesInText(Wire.json.encodeToString(it.fragment)) }.toSet()) }
    @Synchronized fun copy(fragment: NodeFragment) { history.copy(fragment); mutableEntries.value=history.entries();retainImages() }
    @Synchronized fun remove(id: String) { history.remove(id); mutableEntries.value=history.entries();retainImages() }
    fun matching(kind: CapabilityKind) = entries.value.filter { it.fragment.kind==kind }
}
