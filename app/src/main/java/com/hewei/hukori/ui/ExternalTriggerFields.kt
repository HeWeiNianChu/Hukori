package com.hewei.hukori.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

@Composable internal fun ExternalTriggerFields(spec:TriggerSpec,change:(TriggerSpec)->Unit) {
    val context=LocalContext.current
    val repo=(context.applicationContext as HukoriApplication).repository
    val menus by repo.contextMenus.collectAsState()
    val scope=rememberCoroutineScope()
    val active by rememberUpdatedState(LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive=false } }
    fun text(key:String,default:String="")=ExternalTriggers.text(spec,key,default)
    fun set(key:String,value:String) { if(alive && active)change(spec.copy(configuration=spec.configuration+(key to JsonPrimitive(value)))) }
    when(spec.provider) {
        ExternalTriggers.SHARE -> HintText("接收系统分享的文本和附件。附件在本次全部执行结束后释放。来源应用可能未知，来源筛选不作为身份认证。")
        ExternalTriggers.CALL -> {
            EditorField("调用标识",text("tag")){set("tag",it)}
            var copying by remember { mutableStateOf(false) }
            fun copy(shell:Boolean) {
                if(copying || text("tag").isBlank())return
                copying=true
                val tag=text("tag")
                scope.launch {
                    try {
                        val link=withContext(Dispatchers.IO){repo.external.link(tag)}
                        if(alive && active) {
                            val value=if(shell)"am start -a android.intent.action.VIEW -d '$link' -n com.hewei.hukori/com.hewei.hukori.ui.ExternalEntryActivity" else link
                            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("应弦外部调用",value))
                        }
                    } catch(e:Exception) { repo.message.value=e.message.orEmpty() } finally { copying=false }
                }
            }
            Row { EditorIcon("Link","复制调用链接",enabled=text("tag").isNotBlank() && !copying){copy(false)}
                EditorIcon("Terminal","复制 Shell 调用",enabled=text("tag").isNotBlank() && !copying){copy(true)} }
            HintText("标识须完全一致。复制的链接含本机调用密钥，可通过 params 传入独立 JSON 对象。指令分享不携带密钥。")
        }
        ExternalTriggers.MENU -> {
            val selected=text("menuId")
            val draft=selected.isBlank() || menus.entries.none { it.id==selected }
            val seed=remember { UUID.randomUUID().toString() }
            val labels=menus.entries.associate { it.id to it.title }+(if(draft && selected.isNotBlank())mapOf(selected to text("menuTitle").ifBlank { "新菜单项目" })else emptyMap())
            FormPreferences { CapabilityChoice("菜单项目",selected,labels.keys.toList()+"",{id->if(id.isBlank())"新建菜单项目" else labels[id].orEmpty()}) { id ->
                if(alive && active)change(spec.copy(configuration=spec.configuration+mapOf("menuId" to JsonPrimitive(id.ifBlank { UUID.randomUUID().toString() }),"menuTitle" to JsonPrimitive(labels[id].orEmpty()))))
            } }
            HukoriReveal(draft,scene=HukoriDisclosureScene.DependentField) { EditorField("菜单名称",text("menuTitle")){title->
                if(alive && active)change(spec.copy(configuration=spec.configuration+mapOf("menuId" to JsonPrimitive(selected.ifBlank { seed }),"menuTitle" to JsonPrimitive(title))))
            } }
            HintText("菜单直接显示在已加载模块的应用标准文本选择菜单中。新项目随父指令确认后发布；系统项和自定义项的顺序可在设置 / 上下文菜单中调整。")
        }
        ExternalTriggers.BROWSER -> {
            val enabled=text("openAfter","false")=="true"
            var browsers by remember { mutableStateOf<Map<String,String>>(emptyMap()) }
            LaunchedEffect(enabled) { if(enabled)try { browsers=withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(Intent(Intent.ACTION_VIEW,Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE),0)
                    .filter { it.activityInfo.exported && it.activityInfo.packageName!=context.packageName }.take(256)
                    .associate { it.activityInfo.packageName to it.loadLabel(context.packageManager).toString() }
            } } catch(e:kotlinx.coroutines.CancellationException) { throw e } catch(e:Exception) { repo.message.value="无法读取浏览器：${e.message.orEmpty()}" } }
            FormPreferences { FormSwitchPreference("执行成功后继续打开",checked=enabled,onCheckedChange={set("openAfter",it.toString())}) }
            HukoriReveal(enabled,scene=HukoriDisclosureScene.DependentField) {
                FormPreferences { CapabilityChoice("浏览器",text("browserPackage"),(listOf("")+browsers.keys+text("browserPackage").takeIf { it.isNotBlank() }.let(::listOfNotNull)).distinct(),
                    {if(it.isBlank())"每次选择" else browsers[it] ?: it}) {set("browserPackage",it)} }
            }
            HintText("仅处理系统交给应弦打开的 HTTP / HTTPS 链接。本次实际命中的执行全部结束后才决定是否继续打开；目标冲突时选择，离开窗口后不再自动打开。")
        }
    }
}
