package com.hewei.hukori.hook

import android.content.ClipData
import android.content.Intent
import android.os.Build
import android.text.SpannableString
import android.text.SpannedString
import com.hewei.hukori.model.*

/** Captured inside ClipboardService's commit callback. No content resolution or digest here. */
internal data class ClipboardHistoryCapture(
    val items: List<GlobalClipboardItem>, val mimeTypes: List<String>, val label: String,
    val sensitive: Boolean, val selfWrite: String, val capturedAt: Long,
) {
    val bytes get() = 2 * (label.length + mimeTypes.sumOf(String::length) + items.sumOf {
        (it.text?.length ?: 0) + (it.html?.length ?: 0) + (it.uri?.length ?: 0) + (it.intent?.length ?: 0)
    })
    fun entry(source: String): GlobalClipboardEntry {
        val first = items.firstOrNull()
        val text = first?.text.orEmpty()
        val kind = when {
            items.size > 1 -> GlobalClipboardEntryKind.MIXED
            first?.uri != null && mimeTypes.any { it.startsWith("image/") } -> GlobalClipboardEntryKind.IMAGE
            first?.html != null -> GlobalClipboardEntryKind.HTML
            first?.uri != null -> GlobalClipboardEntryKind.URI
            first?.intent != null -> GlobalClipboardEntryKind.INTENT
            text.startsWith("https://", true) || text.startsWith("http://", true) -> GlobalClipboardEntryKind.LINK
            else -> GlobalClipboardEntryKind.TEXT
        }
        return GlobalClipboardEntry(seq = 0, kind = kind, text = text, htmlText = first?.html, uri = first?.uri,
            items = if (items.size > 1 || first?.intent != null) items else emptyList(), mimeTypes = mimeTypes,
            label = label, sensitive = sensitive, createdAt = capturedAt, sourcePackage = source.take(256))
    }
    companion object {
        const val SELF_WRITE_KEY = "com.hewei.hukori.clipboard.write"
        fun token(clip: ClipData?): String = clip?.description?.extras?.getString(SELF_WRITE_KEY)
            ?.takeIf { it.length <= 64 }.orEmpty()

        fun sensitive(clip: ClipData?): Boolean =
            clip?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true

        fun snapshot(clip: ClipData?): ClipboardHistoryCapture? {
            if (clip == null) return null
            require(clip.itemCount in 1..64 && clip.description.mimeTypeCount <= 64)
            var remaining = GlobalClipboardLimits.CAPTURE_BYTES / 2
            fun text(value: CharSequence?, limit: Int): String? {
                if (value == null) return null
                check(value is String || value is SpannedString || value is SpannableString)
                require(value.length <= limit && value.length <= remaining) { "clipboard_capture_too_large" }
                remaining -= value.length
                return value.toString()
            }
            val description = clip.description
            val mime = (0 until description.mimeTypeCount).map { text(description.getMimeType(it), 256)!! }
            val rawLabel = description.label
            check(rawLabel == null || rawLabel is String || rawLabel is SpannedString || rawLabel is SpannableString)
            val label = text(rawLabel?.take(256), 256).orEmpty()
            val items = (0 until clip.itemCount).map { index ->
                val item = clip.getItemAt(index)
                GlobalClipboardItem(text(item.text, GlobalClipboardLimits.TEXT_CHARS), text(item.htmlText, 32768),
                    text(item.uri?.toString(), 4096), text(item.intent?.let { boundedIntent(it, minOf(8192, remaining)) }, 8192))
            }
            return ClipboardHistoryCapture(items, mime, label,
                sensitive(clip), token(clip), System.currentTimeMillis())
        }

        /** Preflight every field serialized by AOSP Intent.toUri before it can allocate a large URI. */
        fun boundedIntent(intent: Intent, maxChars: Int): String {
            var remaining = maxChars.toLong()
            fun reserve(size: Long) {
                remaining -= size
                require(remaining >= 0) { "clipboard_intent_too_large" }
            }
            fun encoded(value: String?) {
                if (value != null) reserve(24L + value.length * 9L)
            }
            fun fields(value: Intent) {
                reserve(128)
                encoded(value.action)
                encoded(value.type)
                if (Build.VERSION.SDK_INT >= 29) encoded(value.identifier)
                encoded(value.`package`)
                value.component?.let { encoded(it.packageName); encoded(it.className) }
                val categories = value.categories.orEmpty()
                require(categories.size <= 64) { "clipboard_intent_too_large" }
                categories.forEach(::encoded)
                val extras = value.extras
                require((extras?.size() ?: 0) <= 64) { "clipboard_intent_too_large" }
                extras?.keySet()?.forEach { key ->
                    @Suppress("DEPRECATION") val extra = extras.get(key)
                    when (extra) {
                        is String -> { encoded(key); encoded(extra) }
                        is Boolean, is Byte, is Char, is Double, is Float, is Int, is Long, is Short -> {
                            encoded(key); reserve(256)
                        }
                        // AOSP omits other values from Intent URI serialization.
                        else -> Unit
                    }
                }
            }
            reserve(intent.dataString?.length?.toLong() ?: 0)
            fields(intent)
            intent.selector?.let { selector ->
                encoded(selector.data?.scheme)
                fields(selector)
            }
            return intent.toUri(Intent.URI_INTENT_SCHEME).also {
                require(it.length <= maxChars) { "clipboard_intent_too_large" }
            }
        }
    }
}
