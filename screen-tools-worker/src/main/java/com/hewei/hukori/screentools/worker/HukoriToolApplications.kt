package com.hewei.hukori.screentools.worker

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import com.hewei.hukori.model.ScreenToolWorkerProtocol

/** App queries/icons are demanded by a particular picker or visible preview, never UI startup. */
internal class HukoriToolApplications(private val context: Context) {
    private val pm get() = context.packageManager
    private data class Snapshot(val kind: String, val pkg: String, val filter: String, val items: List<JSONObject>)
    private val snapshots = LinkedHashMap<Pair<String, String>, Snapshot>()
    fun releaseSession(session: String) { synchronized(snapshots) { snapshots.keys.removeAll { it.first == session } } }
    fun targets(session: String, input: JSONObject, check: () -> Unit): JSONObject {
        val kind = input.optString("kind", "application")
        val pkg = input.optString("package").also { require(it.length <= 255) }
        val filter = input.optString("filter").also { require(it.length <= 256) }
        val query = input.optString("queryId").takeIf { it.isNotEmpty() }?.also(ScreenToolWorkerProtocol::validateId)
        val key = query?.let { session to it }
        if (input.optBoolean("release")) {
            requireNotNull(key)
            synchronized(snapshots) { snapshots.remove(key) }
            return JSONObject().put("released", true)
        }
        if (kind == "labels") {
            val packages = input.getJSONArray("packages").also { require(it.length() <= 128) }
            val items = List(packages.length()) { index ->
                val name = packages.getString(index).also { require(it.length in 1..255) }
                check()
                val info = try { @Suppress("DEPRECATION") pm.getApplicationInfo(name, 0) }
                    catch (_: PackageManager.NameNotFoundException) { null }
                JSONObject().put("package", name).put("installed", info != null)
                    .put("label", info?.loadLabel(pm)?.toString()?.take(256) ?: name)
            }
            return JSONObject().put("items", JSONArray(items))
        }
        if (kind == "customTabs") {
            require(pkg.isNotBlank())
            // AndroidX CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION, fixed wire identity.
            @Suppress("DEPRECATION") val found = pm.queryIntentServices(Intent("android.support.customtabs.action.CustomTabsService").setPackage(pkg), 0)
            check()
            return JSONObject().put("supported", found.any { it.serviceInfo?.let { service -> service.enabled && service.exported && service.applicationInfo.enabled } == true })
        }
        if (key != null && input.optInt("offset") > 0) {
            val snapshot = synchronized(snapshots) { requireNotNull(snapshots[key]) { "应用选择已结束，请重新打开" } }
            require(snapshot.kind == kind && snapshot.pkg == pkg && snapshot.filter == filter)
            check()
            return page(snapshot.items, input).also { if (it.isNull("nextOffset")) synchronized(snapshots) { snapshots.remove(key) } }
        }
        val items = collect(kind, pkg, filter, check)
        check()
        val result = page(items, input)
        if (key != null && !result.isNull("nextOffset")) synchronized(snapshots) {
            check()
            require(snapshots.size < 8 || snapshots.containsKey(key)) { "同时打开的应用选择过多" }
            require(items.sumOf { it.toString().toByteArray(Charsets.UTF_8).size } <= 2 * 1024 * 1024) { "应用候选超过传输预算" }
            snapshots[key] = Snapshot(kind, pkg, filter, items)
        }
        return result
    }
    private fun collect(kind: String, pkg: String, filter: String, check: () -> Unit): List<JSONObject> {
        if (kind == "activity") {
            require(pkg.isNotBlank())
            @Suppress("DEPRECATION") val info = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES)
            val rows = info.activities.orEmpty().filter { it.enabled && it.exported && it.applicationInfo.enabled }.map {
                check()
                JSONObject().put("package", pkg).put("activity", it.name).put("label", it.loadLabel(pm).toString().take(256))
                    .put("system", it.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
            }
            require(rows.size <= 8192)
            return rows.sortedBy { it.getString("label") }
        }
        if (kind == "application") {
            @Suppress("DEPRECATION") val installed = pm.getInstalledApplications(0)
            require(installed.size <= 8192) { "应用候选超过预算" }
            return installed.asSequence().filter { pkg.isBlank() || it.packageName == pkg }.map {
                check()
                JSONObject().put("package", it.packageName).put("activity", "").put("label", it.loadLabel(pm).toString().take(256))
                    .put("system", it.flags and ApplicationInfo.FLAG_SYSTEM != 0)
            }.filter { filter.isBlank() || it.getString("label").contains(filter, true) || it.getString("package").contains(filter, true) }
                .sortedBy { it.getString("label") }.toList()
        }
        val intent = when (kind) {
            "translate", "search" -> Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
            "shareImage" -> Intent(Intent.ACTION_SEND).setType("image/png")
            "shareText" -> Intent(Intent.ACTION_SEND).setType("text/plain")
            "openImage" -> Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://${context.packageName}.screen-tools-images/preview"), "image/png")
            "link" -> Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
            else -> error("未知应用选择类型")
        }
        if (pkg.isNotBlank()) intent.setPackage(pkg)
        @Suppress("DEPRECATION") val found = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        require(found.size <= 8192) { "应用候选超过预算" }
        val items = found.asSequence().filter { it.activityInfo?.let { a -> a.enabled && a.exported && a.applicationInfo.enabled } == true }
            .distinctBy { it.activityInfo.packageName to it.activityInfo.name }.map {
                check()
                JSONObject().put("package", it.activityInfo.packageName).put("activity", it.activityInfo.name)
                    .put("label", it.loadLabel(pm).toString().take(256))
                    .put("system", it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
            }.filter { filter.isBlank() || it.getString("label").contains(filter, true) || it.getString("package").contains(filter,true) }
            .sortedBy { it.getString("label") }.toList()
        return items
    }
    private fun page(items: List<JSONObject>, input: JSONObject): JSONObject {
        val offset = input.optInt("offset").also { require(it in 0..50_000) }
        val page = items.drop(offset).take(100)
        return JSONObject().put("items", JSONArray(page)).put("total", items.size)
            .put("nextOffset", if (offset + page.size < items.size) offset + page.size else JSONObject.NULL)
    }
    fun icon(input: JSONObject): Bitmap {
        val pkg = input.getString("package").also { require(it.length in 1..255) }
        val drawable = input.optString("activity").takeIf { it.isNotBlank() }?.let {
            require(it.length <= 512); pm.getActivityIcon(ComponentName(pkg, it))
        } ?: pm.getApplicationIcon(pkg)
        val size = input.optInt("size", 96).also { require(it in 16..1024) }
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        try { drawable.setBounds(0, 0, size, size); drawable.draw(Canvas(bitmap)); return bitmap }
        catch (error: Throwable) { bitmap.recycle(); throw error }
    }
    fun preview(intent: Intent): JSONObject {
        @Suppress("DEPRECATION") val info = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        if (info == null || !info.enabled || !info.exported || info.packageName == "android" ||
            info.name.contains("ResolverActivity") || info.name.contains("ChooserActivity")) return JSONObject()
        return JSONObject().put("package", info.packageName).put("activity", info.name).put("label", info.loadLabel(pm).toString().take(256))
    }
}
