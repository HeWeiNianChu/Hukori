package com.hewei.hukori.screentools.worker

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.hewei.hukori.model.ScreenToolWorkerProtocol
import com.hewei.hukori.screentools.search.config.EngineType
import com.hewei.hukori.screentools.search.config.SearchContentMode
import com.hewei.hukori.screentools.search.config.SearchEngine
import com.hewei.hukori.screentools.utils.UrlDetector
import org.json.JSONObject

/** Intent construction does not transmit text; only the explicit launch operation does. */
internal class HukoriToolIntents(private val context: Context, private val images: HukoriToolImageStore) {
    fun build(session: String, input: JSONObject, preferences: JSONObject): Intent {
        val text = input.optString("text").also { require(it.length <= ScreenToolWorkerProtocol.MAX_TEXT_UNITS) }
        val force = input.optBoolean("forceChooser")
        val kind = input.getString("kind")
        fun imageUri(): Uri {
            val value = images.describe(input.getString("imageId"), session)
            check(!value.getBoolean("temporary")) { "会话底图须先导出后才能交给外部应用" }
            return Uri.parse(value.getString("uri"))
        }
        fun target(intent: Intent, pkg: String?, activity: String?): Intent = intent.apply {
            require(pkg.orEmpty().length <= 255 && activity.orEmpty().length <= 512)
            if (!activity.isNullOrBlank()) {
                val packageName = requireNotNull(pkg?.takeIf { it.isNotBlank() })
                val value = if ('/' in activity) ComponentName.unflattenFromString(activity)
                    else ComponentName.createRelative(packageName, activity)
                require(value != null && value.packageName == packageName)
                component = value
            }
            else if (!pkg.isNullOrBlank()) setPackage(pkg)
        }
        fun share(image: Boolean, pkg: String? = null, activity: String? = null): Intent {
            val value = Intent(Intent.ACTION_SEND)
            if (image) {
                val uri = imageUri()
                value.type = "image/png"
                value.putExtra(Intent.EXTRA_STREAM,uri)
                value.clipData = ClipData("应弦图片",arrayOf("image/png"),ClipData.Item(uri))
                value.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else { value.type = "text/plain"; value.putExtra(Intent.EXTRA_TEXT,text) }
            target(value,pkg,activity)
            return if (force || pkg.isNullOrBlank()) Intent.createChooser(value,"分享").apply {
                if (image) { clipData = value.clipData; addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            } else value
        }
        fun process(saved: String): Intent {
            check(saved.isNotBlank()) { "请先选择目标应用" }
            val component = ComponentName.unflattenFromString(saved)
            return target(Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain"), component?.packageName ?: saved, component?.className)
                .putExtra(Intent.EXTRA_PROCESS_TEXT,text).putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY,true)
        }
        fun link(template: String, pkg: String? = null, customTabs: Boolean = false): Intent {
            require(template.isNotBlank() && template.length <= 8192) { "打开链接尚未配置" }
            val raw = template.replace("%s",Uri.encode(text)).replace("%q",text)
            val uri = Uri.parse(raw)
            require(!uri.scheme.isNullOrBlank() && uri.scheme !in setOf("file","javascript","data")) { "此链接不能作为外部应用入口" }
            return (if (raw.startsWith("intent://", true)) Intent.parseUri(raw, Intent.URI_INTENT_SCHEME)
                else Intent(Intent.ACTION_VIEW,uri).addCategory(Intent.CATEGORY_BROWSABLE)).apply {
                if (!pkg.isNullOrBlank()) setPackage(pkg)
                if (customTabs) putExtras(android.os.Bundle().apply { putBinder("android.support.customtabs.extra.SESSION",null) })
            }
        }
        val intent = when (kind) {
            "pickImage" -> Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(PICK_IMAGE, true)
            "shareText" -> share(false,input.optString("package").ifBlank { null },input.optString("activity").ifBlank { null })
            "shareImage" -> {
                val saved = if (force) "" else preferences.optString("key_default_share_image_app")
                val component = ComponentName.unflattenFromString(saved)
                share(true,input.optString("package").ifBlank { component?.packageName ?: saved },
                    input.optString("activity").ifBlank { component?.className.orEmpty() })
            }
            "openImage" -> Intent(Intent.ACTION_VIEW).setDataAndType(imageUri(),"image/png").apply {
                clipData = ClipData("应弦图片",arrayOf("image/png"),ClipData.Item(data))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val saved = preferences.optString("key_image_app")
                if (saved.isNotBlank() && !force) {
                    val component = ComponentName.unflattenFromString(saved)
                    target(this, component?.packageName ?: saved, component?.className)
                }
            }
            "link" -> link(requireNotNull(UrlDetector.findFirstUrl(text)?.let(UrlDetector::normalizeForOpening)) { "未找到可打开的链接" })
            "routedLink" -> link(input.getString("url"), input.optString("package")).apply {
                target(this, input.optString("package"), input.optString("activity"))
                if (input.optBoolean("excludeFromRecents")) addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            }
            "translate" -> if (preferences.optString("key_translation_link").isNotBlank()) link(preferences.getString("key_translation_link"))
                else process(preferences.optString("key_translation_app"))
            "search" -> if (preferences.optString("key_search_link").isNotBlank()) link(preferences.getString("key_search_link"))
                else process(preferences.optString("key_search_app"))
            "notifications" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,context.packageName)
            "engine" -> {
                val engine = requireNotNull(SearchEngine.toModel(input.getString("engine"))) { "搜索引擎配置无效" }
                val mode = input.optString("contentMode").takeIf { it.isNotEmpty() }?.let(SearchContentMode::valueOf)
                    ?: engine.resolveContentMode(text.isNotBlank(),input.has("imageId"))
                check(mode != SearchContentMode.ASK) { "请先选择搜索文字还是图片" }
                if (mode == SearchContentMode.IMAGE) share(true,engine.imageShareTargetPackage(),engine.imageShareTargetActivity())
                else when (engine.engineType) {
                    EngineType.DIRECT_LINK -> link(engine.searchLink.orEmpty(),engine.targetPackage,engine.useCustomTabs)
                    EngineType.SHARE_TO_APP -> share(false,engine.targetPackage,engine.targetActivity)
                    EngineType.JUMP_TO_ACTIVITY -> target(Intent(),engine.targetPackage,engine.targetActivity).also {
                        require(it.component != null) { "请配置搜索目标 Activity" }
                    }
                    EngineType.EXTERN_JUMP_LINK -> link(engine.externJumpLink.orEmpty(),engine.externJumpPackage,engine.useCustomTabs)
                    EngineType.SHARE_IMAGE_TO_APP -> error("图片搜索没有可用图片")
                }
            }
            else -> error("未知外部打开操作")
        }
        if (kind != "pickImage") intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (input.optBoolean("freeform")) intent.putExtra(FREEFORM, true)
        // A missing/private target is rejected before issuing a one-shot launch capability.
        fun available() = context.packageManager.resolveActivity(intent,android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.let { it.exported && it.enabled && it.applicationInfo.enabled } == true
        if (kind == "routedLink" && !available()) {
            intent.component = null
            if (!available()) intent.setPackage(null)
        }
        check(available()) { "没有可打开此内容的应用" }
        return intent
    }
    companion object {
        const val FREEFORM = "com.hewei.hukori.screen_tools.launchFreeform"
        const val PICK_IMAGE = "com.hewei.hukori.screen_tools.pickImage"
    }
}
