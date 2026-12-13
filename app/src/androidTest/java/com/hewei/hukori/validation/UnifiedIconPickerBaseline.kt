// Benchmark fixture from 26659f7 (prior UI). Kept in the isolated test APK only.
package com.hewei.hukori.validation

import com.hewei.hukori.ui.*
import androidx.compose.ui.platform.testTag

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.icons.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import com.hewei.hukori.artwork.legacy.MiuixIcons
import com.hewei.hukori.artwork.legacy.extended.*
import top.yukonga.miuix.kmp.menu.OverlayIconDropdownMenu
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable internal fun UnifiedIconPickerBaseline(vm: HukoriViewModel,key: String,back: ()->Unit,component: Boolean = false,selection:String?=null,onChoose:((String)->Unit)?=null) {
    val draft = if(!component && onChoose==null)rememberDraft(vm,key) { RuleDefinition() } else null
    val definition=if(component)remember(key){vm.repo.readDraft(key)?.let { Wire.json.decodeFromString<CapabilityDefinition>(it) }} else null
    val selectedIcon=selection ?: draft?.rule?.icon ?: definition?.icon.orEmpty()
    var query by rememberSaveable { mutableStateOf("") }
    var family by rememberSaveable { mutableStateOf("全部") }
    var category by rememberSaveable { mutableStateOf("常用") }
    val context=LocalContext.current
    val entries by produceState<List<IconEntry>>(emptyList(),onChoose!=null) { value = withContext(Dispatchers.IO) {
        IconRegistry.entries + if(onChoose!=null) {
            @Suppress("DEPRECATION") val apps=context.packageManager.getInstalledApplications(0)
            apps.map { app->IconEntry("app://${app.packageName}",app.loadLabel(context.packageManager).toString(),"应用"){MiuixIcons.Layers} }.sortedBy { it.name }
        } else emptyList()
    } }
    val recent = remember { vm.repo.recentIcons().split('|').filter { it.isNotEmpty() } }
    fun choose(entry: IconEntry) {
        if(onChoose!=null)onChoose(entry.id)
        else if(component) { val current=vm.repo.readDraft(key)?.let { Wire.json.decodeFromString<CapabilityDefinition>(it) } ?: return
            vm.repo.writeDraft(key,Wire.json.encodeToString(CapabilityDefinition.serializer(),current.copy(icon=entry.id)))
        }else draft!!.update(draft.rule.copy(icon = entry.id))
        vm.repo.saveRecentIcons((listOf(entry.id)+recent).distinct().take(30).joinToString("|")); back()
    }
    SearchPage("选择图标",query,{ query = it },searchLabel = "搜索用途或名称，如复制、定位、星期",back = back,extra = {
        FormPreferences {
            CapabilityChoice("用途分类",category,UnifiedIconCategoryBaseline.names.filter{it!="应用" || onChoose!=null}){category=it}
            CapabilityChoice("图标来源",family,listOf("全部","Miuix","Material","Tabler")+if(onChoose!=null)listOf("应用")else emptyList()){family=it}
        }
    }) { padding,searching ->
        val effectiveQuery = if(searching) query else ""
        val filtered by produceState<List<IconEntry>>(emptyList(),entries,family,category,effectiveQuery) {
            value = withContext(Dispatchers.Default) { entries.filter {
            (family=="全部" || it.family.equals(family,true)) &&
                (if(effectiveQuery.isBlank())UnifiedIconCategoryBaseline.inCategory(it.id,it.name,category,recent) else
                    effectiveQuery.trim().split(Regex("\\s+")).all{word->it.name.contains(word,true) || UnifiedIconCategoryBaseline.keywords(it.name).contains(word,true)})
        }.let { if(category == "最近使用") it.sortedBy { entry -> recent.indexOf(entry.id) } else it } }
        }
        LazyVerticalGrid(columns = GridCells.Adaptive((84f * LocalDensity.current.fontScale.coerceAtLeast(1f)).dp),modifier = Modifier.fillMaxSize().padding(padding),contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 12.dp + com.hewei.hukori.ui.design.pageBottomInset),
            horizontalArrangement = Arrangement.spacedBy(6.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(filtered,key = { it.id }) { entry ->
                Card(onClick = { choose(entry) },modifier = Modifier.animateItem().testTag("baseline_icon_${entry.id}"),colors = CardDefaults.defaultColors(color = if(entry.id == selectedIcon) MiuixTheme.colorScheme.tertiaryContainer else MiuixTheme.colorScheme.surfaceContainer)) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 14.dp,horizontal = 4.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if(entry.id.startsWith("app://")) {
                            val bitmap by produceState<android.graphics.Bitmap?>(null,entry.id) {
                                value=withContext(Dispatchers.IO) { runCatching { context.packageManager.getApplicationIcon(entry.id.removePrefix("app://")).toBitmap(64,64) }.getOrNull() }
                            }
                            bitmap?.let { Image(it.asImageBitmap(),entry.name,Modifier.size(26.dp)) } ?: Icon(MiuixIcons.Layers,entry.name,Modifier.size(26.dp))
                        } else Icon(entry.vector(),entry.name,Modifier.size(26.dp),tint = MiuixTheme.colorScheme.onSurface)
                        val purpose=UnifiedIconCategoryBaseline.keywords(entry.name).substringBefore(' ')
                        Text(purpose.ifBlank{entry.name},style = MiuixTheme.textStyles.footnote2,maxLines = 2,overflow = TextOverflow.Ellipsis)
                        if(purpose.isNotBlank())Text(entry.name,style=MiuixTheme.textStyles.footnote2,color=MiuixTheme.colorScheme.onSurfaceVariantSummary,maxLines=2,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
            if(filtered.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { if(entries.isEmpty())LoadingPlaceholder() else EmptyState("没有匹配的图标","尝试中文用途、原名称，或选择其他分类",MiuixIcons.Search) }
        }
    }
}
