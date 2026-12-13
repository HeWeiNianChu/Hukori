package com.hewei.hukori.screentools.worker

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** User-private persistence, called only on the app's I/O lane. No database work in system UI. */
internal class HukoriToolRepository(context: Context) : SQLiteOpenHelper(context, "hukori-screen-tools.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE preferences (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        db.execSQL("CREATE TABLE pins (id TEXT PRIMARY KEY NOT NULL, type TEXT NOT NULL, text TEXT, imageId TEXT, createdAt INTEGER NOT NULL, pinnedAt INTEGER NOT NULL, reminderAt INTEGER NOT NULL, category TEXT NOT NULL, contentHash TEXT NOT NULL)")
        db.execSQL("CREATE TABLE exports (id TEXT PRIMARY KEY NOT NULL, uri TEXT NOT NULL, displayName TEXT NOT NULL, deleteAt INTEGER NOT NULL, state TEXT NOT NULL)")
        db.execSQL("CREATE INDEX pin_order ON pins(pinnedAt DESC, createdAt DESC)")
        db.execSQL("CREATE INDEX pin_content ON pins(category, contentHash)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, next: Int) { error("未知屏幕工具存储升级") }
    @Synchronized fun preferences(): JSONObject = JSONObject().also { out ->
        readableDatabase.rawQuery("SELECT key,value FROM preferences", null).use { c ->
            while (c.moveToNext()) out.put(c.getString(0), JSONObject(c.getString(1)).get("value"))
        }
    }
    @Synchronized fun setPreference(key: String, value: Any) {
        if (key == com.hewei.hukori.screentools.link.HukoriLinkConfig.KEY)
            com.hewei.hukori.screentools.link.HukoriLinkConfig.decode(value as String)
        if (key == "search_engines") {
            val engines = requireNotNull(com.hewei.hukori.screentools.search.config.SearchEngine.toModelList(value as String))
            com.hewei.hukori.screentools.search.config.SearchEngine.validate(engines)
        }
        require(key.length in 1..128 && key.all { it.isLetterOrDigit() || it in "_-." })
        val payload = JSONObject().put("value", value).toString()
        require(payload.toByteArray(Charsets.UTF_8).size <= 65536) { "单项工具偏好超过预算" }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val exists = db.rawQuery("SELECT 1 FROM preferences WHERE key=?", arrayOf(key)).use { it.moveToFirst() }
            if (!exists) require(DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM preferences", null) < 256) { "工具偏好超过预算" }
            val bytes = DatabaseUtils.longForQuery(db, "SELECT COALESCE(SUM(LENGTH(CAST(value AS BLOB)) + LENGTH(CAST(key AS BLOB))),0) FROM preferences WHERE key<>?", arrayOf(key))
            require(bytes + key.toByteArray(Charsets.UTF_8).size + payload.toByteArray(Charsets.UTF_8).size <= 256 * 1024) { "工具偏好总量超过预算" }
            check(db.insertWithOnConflict("preferences", null, ContentValues().apply { put("key", key); put("value", payload) }, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    @Synchronized fun updatePreference(key: String, update: (Any?) -> Any) {
        val current = readableDatabase.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(key)).use {
            if (it.moveToFirst()) JSONObject(it.getString(0)).get("value") else null
        }
        setPreference(key, update(current))
    }
    private fun item(c: Cursor): JSONObject = JSONObject().apply {
        for (i in 0 until c.columnCount) put(c.getColumnName(i), if (c.isNull(i)) JSONObject.NULL else
            if (c.getColumnName(i) in setOf("createdAt", "pinnedAt", "reminderAt")) c.getLong(i) else c.getString(i))
    }
    /** Byte-bounded pages preserve all pins, including very long texts, without Binder truncation. */
    @Synchronized fun pins(offset: Int = 0, limit: Int = 100, category: String = "all", preview: Boolean = false): JSONObject {
        require(offset in 0..1000 && limit in 1..100)
        requireCategory(category, all = true)
        val where = if (category == "all") "" else " WHERE category=?"
        val args = if (category == "all") emptyArray() else arrayOf(category)
        val total = DatabaseUtils.longForQuery(readableDatabase, "SELECT COUNT(*) FROM pins$where", args).toInt()
        val values = JSONArray()
        var bytes = 0
        readableDatabase.rawQuery("SELECT * FROM pins$where ORDER BY pinnedAt DESC,createdAt DESC,id LIMIT ? OFFSET ?", args + arrayOf(limit.toString(), offset.toString())).use { c ->
            while (c.moveToNext()) {
                val entry = item(c)
                if (preview && !entry.isNull("text")) {
                    val text = entry.getString("text")
                    var end = minOf(text.length, 1024)
                    if (end < text.length && end > 0 && text[end - 1].isHighSurrogate()) end--
                    entry.put("text", text.substring(0, end)).put("textTruncated", end != text.length)
                }
                val size = entry.toString().toByteArray(Charsets.UTF_8).size
                if (values.length() > 0 && bytes + size > 384 * 1024) break
                require(size <= 384 * 1024) { "单个 Pin 超过传输预算" }
                values.put(entry); bytes += size
            }
        }
        val next = offset + values.length()
        return JSONObject().put("items", values).put("total", total).put("nextOffset", if (next < total) next else JSONObject.NULL)
    }
    @Synchronized fun find(id: String): JSONObject? = readableDatabase.rawQuery("SELECT * FROM pins WHERE id=?", arrayOf(id)).use { c ->
        if (c.moveToFirst()) item(c) else null
    }
    @Synchronized fun findByHash(category: String, hash: String): JSONObject? = readableDatabase.rawQuery(
        "SELECT * FROM pins WHERE category=? AND contentHash=? LIMIT 1", arrayOf(category, hash)).use { if (it.moveToFirst()) item(it) else null }
    @Synchronized fun add(type: String, text: String?, imageId: String?, category: String, contentHash: String = ""): JSONObject {
        require(type in setOf("TEXT", "IMAGE")); requireCategory(category)
        val content = text?.trim()
        require((content?.length ?: 0) <= 65536 && (type != "TEXT" || !content.isNullOrEmpty()))
        if (type == "IMAGE") require(imageId?.matches(IMAGE_ID) == true)
        require(contentHash.isEmpty() || contentHash.matches(Regex("[a-f0-9]{64}")))
        val id = UUID.randomUUID().toString(); val now = System.currentTimeMillis(); val db = writableDatabase
        db.beginTransaction()
        try {
            require(DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM pins", null) < 1000) { "Pin 池已达到上限，请整理后再添加" }
            db.insertOrThrow("pins", null, ContentValues().apply {
                put("id", id); put("type", type); put("text", content); put("imageId", imageId)
                put("createdAt", now); put("pinnedAt", 0L); put("reminderAt", 0L); put("category", category); put("contentHash", contentHash)
            })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return requireNotNull(find(id))
    }
    @Synchronized fun update(id: String, field: String, value: Long): JSONObject {
        require(field in setOf("pinnedAt", "reminderAt") && value >= 0)
        require(writableDatabase.update("pins", ContentValues().apply { put(field, value) }, "id=?", arrayOf(id)) == 1) { "Pin 已不存在" }
        return requireNotNull(find(id))
    }
    @Synchronized fun toggleTop(id: String): JSONObject {
        val current = requireNotNull(find(id)) { "Pin 已不存在" }
        return update(id, "pinnedAt", if (current.getLong("pinnedAt") > 0) 0L else System.currentTimeMillis())
    }
    @Synchronized fun delete(id: String): JSONObject? {
        val item = find(id) ?: return null
        check(writableDatabase.delete("pins", "id=?", arrayOf(id)) == 1)
        return item
    }
    /** GestureEVO's clear action keeps pinned items. Caller deletes only these owned image copies. */
    @Synchronized fun clearCandidates(category: String): List<JSONObject> {
        requireCategory(category, all = true)
        val where = "pinnedAt=0" + if (category == "all") "" else " AND category=?"
        val args = if (category == "all") null else arrayOf(category)
        return readableDatabase.rawQuery("SELECT * FROM pins WHERE $where", args).use { c ->
            buildList { while (c.moveToNext()) add(item(c)) }
        }
    }
    @Synchronized fun expiredAutoSaved(before: Long): List<JSONObject> = readableDatabase.rawQuery(
        "SELECT * FROM pins WHERE category='screen_content' AND pinnedAt=0 AND createdAt<?", arrayOf(before.toString())).use { c ->
        buildList { while (c.moveToNext()) add(item(c)) }
    }
    @Synchronized fun claimReminder(id: String, expected: Long): Boolean = writableDatabase.update("pins",
        ContentValues().apply { put("reminderAt", 0L) }, "id=? AND reminderAt=?", arrayOf(id, expected.toString())) == 1
    @Synchronized fun reminders(): List<JSONObject> = readableDatabase.rawQuery("SELECT * FROM pins WHERE reminderAt>0", null).use { c ->
        buildList { while (c.moveToNext()) add(item(c)) }
    }
    @Synchronized fun recordExport(id: String, uri: String, name: String, deleteAt: Long) {
        require(id.matches(IMAGE_ID) && deleteAt >= 0)
        require(DatabaseUtils.longForQuery(writableDatabase, "SELECT COUNT(*) FROM exports", null) < 2000) { "图库输出记录已达到上限" }
        if (deleteAt > 0) require(DatabaseUtils.longForQuery(writableDatabase, "SELECT COUNT(*) FROM exports WHERE deleteAt>0", null) < 128) { "临时图库图片数量已达到上限" }
        writableDatabase.insertOrThrow("exports", null, ContentValues().apply {
            put("id", id); put("uri", uri); put("displayName", name); put("deleteAt", deleteAt); put("state", "PENDING")
        })
    }
    @Synchronized fun exportWritten(id: String, deleteAt: Long) {
        check(writableDatabase.update("exports", ContentValues().apply { put("state", "WRITTEN"); put("deleteAt", deleteAt) }, "id=?", arrayOf(id)) == 1)
    }
    private fun exportItem(c: Cursor): JSONObject = JSONObject().put("id", c.getString(0)).put("uri", c.getString(1))
        .put("displayName", c.getString(2)).put("deleteAt", c.getLong(3)).put("state", c.getString(4))
    @Synchronized fun export(id: String): JSONObject? = readableDatabase.rawQuery("SELECT id,uri,displayName,deleteAt,state FROM exports WHERE id=?", arrayOf(id)).use {
        if (it.moveToFirst()) exportItem(it) else null
    }
    @Synchronized fun expiringExports(): List<JSONObject> = readableDatabase.rawQuery("SELECT id,uri,displayName,deleteAt,state FROM exports WHERE deleteAt>0 AND state='WRITTEN'", null).use { c ->
        buildList { while (c.moveToNext()) add(exportItem(c)) }
    }
    @Synchronized fun forgetExport(id: String) { writableDatabase.delete("exports", "id=?", arrayOf(id)) }
    companion object {
        val IMAGE_ID = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private fun requireCategory(value: String, all: Boolean = false) { require(value in setOf("general", "screen_content") || all && value == "all") }
    }
}
