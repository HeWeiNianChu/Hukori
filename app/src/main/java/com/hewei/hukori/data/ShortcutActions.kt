package com.hewei.hukori.data

import android.content.*
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import com.hewei.hukori.MainActivity
import com.hewei.hukori.R
import com.hewei.hukori.model.RuleDefinition
import com.hewei.hukori.model.isCommand

class ShortcutActions(private val context: Context, private val repo: Repository) {
    private val manager get() = context.getSystemService(ShortcutManager::class.java)
    fun link(rule: RuleDefinition): String = Uri.Builder().scheme("hukori").authority("run")
        .appendPath(rule.id).appendQueryParameter("token", repo.shortcutToken(rule.id)).build().toString()
    fun shell(rule: RuleDefinition): String = "am start -a android.intent.action.VIEW -d '${link(rule)}' -p ${context.packageName}"
    private fun info(rule: RuleDefinition): ShortcutInfo = ShortcutInfo.Builder(context, rule.id)
        .setShortLabel(rule.name.take(40)).setLongLabel(rule.name)
        .setIcon(Icon.createWithResource(context, R.drawable.ic_hukori_mark))
        .setIntent(Intent(Intent.ACTION_VIEW, Uri.parse(link(rule)), context, MainActivity::class.java))
        .build()
    fun pin(rule: RuleDefinition) {
        check(manager.isRequestPinShortcutSupported) { "当前桌面不支持固定快捷方式" }
        check(manager.requestPinShortcut(info(rule), null)) { "桌面未接受创建请求" }
    }
    fun dynamicIds(): Set<String> = manager.dynamicShortcuts.map { it.id }.toSet()
    fun isDynamic(id: String): Boolean = manager.dynamicShortcuts.any { it.id == id }
    fun addDynamic(rule: RuleDefinition) {
        check(isDynamic(rule.id) || manager.dynamicShortcuts.size < manager.maxShortcutCountPerActivity) { "已达到桌面动态快捷方式上限" }
        check(manager.addDynamicShortcuts(listOf(info(rule)))) { "创建失败，请稍后重试" }
    }
    fun removeDynamic(id: String) = manager.removeDynamicShortcuts(listOf(id))
    fun removeDeleted(ids: Set<String>) {
        manager.removeDynamicShortcuts(ids.toList())
        manager.disableShortcuts(ids.toList(), "这条指令已被删除")
    }
    fun resolve(uri: Uri?): RuleDefinition? {
        if(uri?.scheme != "hukori" || uri.host != "run") return null
        val id = uri.pathSegments.singleOrNull() ?: return null
        check(repo.verifyShortcut(id, uri.getQueryParameter("token").orEmpty())) { "快捷链接无效" }
        return repo.getRule(id).takeIf { it.isCommand } ?: error("指令不存在")
    }
}
