package com.hewei.hukori.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.ImageAssetStore
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.LocalHukoriContentActive
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.*

private fun wallpaperDraft(node: ScriptNode) = WallpaperSpec(ControlCapabilities.text(node, "image"),
    runCatching { WallpaperTarget.valueOf(ControlCapabilities.text(node, "target", "BOTH")) }.getOrDefault(WallpaperTarget.BOTH))

@Composable internal fun WallpaperActionFields(vm: HukoriViewModel, node: ScriptNode, change: (ScriptNode) -> Unit) {
    val context = LocalContext.current.applicationContext
    val editKey = LocalNodeEditKey.current
    val current by rememberUpdatedState(node)
    val latest by rememberUpdatedState(change)
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val alive = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(Unit) { onDispose { alive.set(false) } }
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    fun accepts() = alive.get() && active && vm.repo.edits.nodeEdit(editKey)?.closed == false
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && accepts() && !loading) scope.launch {
            loading = true
            var lease: ImageAssetStore.Lease? = null
            try {
                // Acquire the import lease even if navigation cancels during a blocking read.
                val imported = withContext(NonCancellable + Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openInputStream(uri)) { "图片无法读取" }.use { ImageAssetStore.get(context).import(it) }
                }
                lease = imported.second
                if (accepts() && currentCoroutineContext().isActive) {
                    val spec = wallpaperDraft(current)
                    latest(WallpaperAction.withSpec(current, spec.copy(image = WallpaperAction.ASSET_PREFIX + imported.first)))
                    error = ""
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (accepts()) error = e.message ?: "图片读取失败" }
            finally { withContext(NonCancellable + Dispatchers.IO) { lease?.close() }; loading = false }
        }
    }
    val spec = wallpaperDraft(node)
    fun set(next: WallpaperSpec) { if (accepts()) change(WallpaperAction.withSpec(node, next)) }
    FormFields {
        EditorField("图片地址 / 引用", spec.image, reference = true, referenceKey = "wallpaper.${node.id}.image") { set(spec.copy(image = it)) }
    }
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        // Let native text and padding determine the height at larger font scales.
        // Keep that measured slot while importing, without exposing an invisible action.
        TextButton(
            "选择本地图片",
            { if (!loading && accepts()) picker.launch(arrayOf("image/*")) },
            Modifier.fillMaxWidth().alpha(if (loading) 0f else 1f)
                .then(if (loading) Modifier.clearAndSetSemantics { } else Modifier),
            enabled = !loading,
        )
        if (loading) InfiniteProgressIndicator()
    }
    FormPreferences {
        CapabilityChoice("设置范围", spec.target.name, WallpaperTarget.entries.map { it.name }, {
            when (it) { "HOME" -> "桌面"; "LOCK" -> "锁屏"; else -> "桌面和锁屏" }
        }) { set(spec.copy(target = WallpaperTarget.valueOf(it))) }
    }
    HintText("支持本地路径、content URI、HTTP(S) 和图片引用。图片按屏幕比例居中填充，保留 EXIF 方向；本地选择的原图随指令保存和分享。")
    HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error, true) }
}
