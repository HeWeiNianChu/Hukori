package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

@Serializable
enum class GlobalClipboardEntryKind { TEXT, LINK, HTML, IMAGE, URI, INTENT, MIXED }

@Serializable
data class GlobalClipboardEntry(
    val id: String = UUID.randomUUID().toString(),
    val seq: Long,
    val kind: GlobalClipboardEntryKind,
    val text: String = "",
    val preview: String = previewOf(text),
    val charCount: Int = text.length,
    val htmlText: String? = null,
    val uri: String? = null,
    val mimeTypes: List<String> = emptyList(),
    val pinned: Boolean = false,
    val pinnedAt: Long = 0,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
    val copyCount: Int = 1,
    val sourcePackage: String = "",
    val sourceAppName: String = "",
    val foregroundPackage: String = "",
    val foregroundAppName: String = "",
    val origin: String = "SYSTEM",
    val label: String = "",
    val sensitive: Boolean = false,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val imageBytes: Long = 0,
    val images: List<GlobalClipboardImage> = emptyList(),
    val items: List<GlobalClipboardItem> = emptyList(),
    val contentHash: String = hash(kind, text, htmlText, uri, mimeTypes, items),
    val bodyComplete: Boolean = true,
    val revision: Long = seq,

) {
    init {
        require(VALID_ID.matches(id))
        require(seq >= 0 && revision >= 0)
        require(text.length <= GlobalClipboardLimits.TEXT_CHARS && preview.length <= 240)
        require(htmlText == null || htmlText.length <= 32768)
        require(uri == null || uri.length <= 4096)
        require(label.length <= 256)
        require(listOf(sourcePackage, foregroundPackage, sourceAppName, foregroundAppName).all { it.length <= 256 })
        require(items.size <= 64 && images.size <= 64)
        require(payloadBytes() <= GlobalClipboardLimits.ENTRY_BYTES) { "剪贴板内容超过保存上限" }
        require(charCount >= 0)
        require(createdAt >= 0 && updatedAt >= 0)
        require(copyCount >= 1)
        require(imageWidth >= 0 && imageHeight >= 0 && imageBytes >= 0)
        require(VALID_HASH.matches(contentHash))
        require(mimeTypes.size <= 64 && mimeTypes.all { it.length <= 256 })
    }

    fun payloadBytes(): Int = 2 * (text.length + (htmlText?.length ?: 0) + (uri?.length ?: 0) +
        items.sumOf { (it.text?.length ?: 0) + (it.html?.length ?: 0) + (it.uri?.length ?: 0) + (it.intent?.length ?: 0) })

    fun withText(value: String, at: Long): GlobalClipboardEntry {
        require(kind in setOf(GlobalClipboardEntryKind.TEXT, GlobalClipboardEntryKind.LINK, GlobalClipboardEntryKind.HTML)) { "此类型不支持文字编辑" }
        val nextKind = if (value.startsWith("https://", true) || value.startsWith("http://", true)) GlobalClipboardEntryKind.LINK else GlobalClipboardEntryKind.TEXT
        return copy(kind = nextKind, text = value, preview = previewOf(value), charCount = value.length,
            htmlText = null, uri = null, mimeTypes = listOf("text/plain"), items = emptyList(),
            images = emptyList(), imageWidth = 0, imageHeight = 0, imageBytes = 0,
            contentHash = hash(nextKind, value, null, null, listOf("text/plain")),
            updatedAt = at, origin = "EDITED", bodyComplete = true)
    }

    /** Lists and mutation acknowledgements never transport complete bodies over Binder. */
    fun listing() = copy(text = preview, htmlText = null, items = emptyList(), images = images.take(1),
        mimeTypes = mimeTypes.take(4), uri = uri?.takeIf { it.length <= 256 }, bodyComplete = false)

    fun asMap(): Map<String, Any?> = mapOf("entryId" to id, "id" to id, "seq" to seq, "revision" to revision, "type" to kind.name,
        "text" to text, "preview" to preview, "charCount" to charCount, "htmlText" to htmlText,
        "uri" to uri, "mimeTypes" to mimeTypes, "pinned" to pinned, "createdAt" to createdAt,
        "updatedAt" to updatedAt, "copyCount" to copyCount, "sourcePackage" to sourcePackage,
        "sourceAppName" to sourceAppName, "foregroundPackage" to foregroundPackage,
        "foregroundAppName" to foregroundAppName, "sensitive" to sensitive, "label" to label,
        "items" to items.map { mapOf("text" to it.text, "htmlText" to it.html, "uri" to it.uri, "intent" to it.intent) })

    companion object {
        private val VALID_ID = Regex("[A-Za-z0-9-]{1,64}")
        private val VALID_HASH = Regex("[0-9a-f]{64}")

        fun previewOf(value: String, maxLength: Int = 240): String {
            require(maxLength > 0)
            val normalized = value.replace("\r\n", "\n").replace('\r', '\n')
                .lineSequence().map(String::trimEnd).filter(String::isNotBlank).joinToString(" ")
            return if (normalized.length <= maxLength) normalized else normalized.take(maxLength - 1) + "…"
        }

        fun hash(kind: GlobalClipboardEntryKind, text: String, html: String?, uri: String?, mimeTypes: List<String>,
            items: List<GlobalClipboardItem> = emptyList()): String {
            val digest = MessageDigest.getInstance("SHA-256")
            fun add(value: String?) {
                digest.update(if (value == null) 0.toByte() else 1.toByte())
                val bytes = value.orEmpty().toByteArray(StandardCharsets.UTF_8)
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
                digest.update(bytes)
            }
            add(kind.name)
            add(text.replace("\r\n", "\n").replace('\r', '\n'))
            add(html?.replace("\r\n", "\n")?.replace('\r', '\n'))
            add(uri)
            add(mimeTypes.size.toString())
            mimeTypes.sorted().forEach(::add)
            add(items.size.toString())
            items.forEach { item ->
                add(item.text?.replace("\r\n", "\n")?.replace('\r', '\n'))
                add(item.html?.replace("\r\n", "\n")?.replace('\r', '\n'))
                add(item.uri)
                add(item.intent)
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }


    }
}

@Serializable
data class GlobalClipboardImage(val name: String, val width: Int, val height: Int, val bytes: Long,
    val mimeType: String = "image/*") {
    init {
        require(name.matches(Regex("[0-9a-f]{64}")))
        require(width > 0 && height > 0 && bytes in 1..(3L * 1024 * 1024))
        require(mimeType.startsWith("image/") && mimeType.length <= 256)
    }
}

@Serializable
data class GlobalClipboardSettings(
    val autoCapture: Boolean = true,
    val automaticDeduplication: Boolean = true,
    val duplicateMovesToTop: Boolean = true,
    val captureImages: Boolean = true,
    val recordSensitive: Boolean = false,
    val retentionLimit: Int = DEFAULT_RETENTION,
    val pinnedLimit: Int = DEFAULT_PINNED_LIMIT,
    val imageCacheBytes: Long = DEFAULT_IMAGE_CACHE_BYTES,
    val ignoredPackages: Set<String> = emptySet(),
    val ignoredApplicationSetIds: Set<String> = emptySet(),
    val defaultClickAction: String = "PASTE_AND_CLOSE",
    val heightPercent: Int = 55,
    val capture: String = "NORMAL",
    val emitSelfWrites: Boolean = false,

) {
    init {
        require(retentionLimit in RETENTION_LIMITS)
        require(pinnedLimit in 1..100)
        require(ignoredApplicationSetIds.size <= 64 && ignoredApplicationSetIds.all { it.length in 1..128 })
        require(defaultClickAction in setOf("PASTE_AND_CLOSE", "COPY_AND_CLOSE", "PASTE_KEEP_OPEN"))
        require(heightPercent in setOf(45, 55, 65))
        require(capture in setOf("NORMAL", "SECURE"))
        require(imageCacheBytes in IMAGE_CACHE_LIMITS)
        require(ignoredPackages.size <= 256 && ignoredPackages.all { it.length in 1..255 })
    }

    companion object {
        val RETENTION_LIMITS = setOf(200, 500, 1000, 2000, 5000)
        val IMAGE_CACHE_LIMITS = setOf(16L, 32L, 64L).map { it * 1024 * 1024 }.toSet()
        const val DEFAULT_RETENTION = 500
        const val DEFAULT_PINNED_LIMIT = 100
        const val DEFAULT_IMAGE_CACHE_BYTES = 32L * 1024 * 1024
    }
}

@Serializable
enum class GlobalClipboardScope { DEFAULT, CHRONO, PINNED, UNPINNED }
@Serializable
enum class GlobalClipboardSourceField { EITHER, SOURCE, FOREGROUND }

@Serializable
data class GlobalClipboardQuery(
    val text: String = "",
    val kinds: Set<GlobalClipboardEntryKind> = emptySet(),
    val scope: GlobalClipboardScope = GlobalClipboardScope.DEFAULT,
    val sourcePackages: Set<String> = emptySet(),
    val sourceField: GlobalClipboardSourceField = GlobalClipboardSourceField.EITHER,
    val updatedAfter: Long? = null,
    val updatedBefore: Long? = null,
) {
    init {
        require(text.length <= 4096)
        require(sourcePackages.size <= 256 && sourcePackages.all { it.length <= 255 })
        require(updatedAfter == null || updatedAfter >= 0)
        require(updatedBefore == null || updatedBefore >= 0)
        require(updatedAfter == null || updatedBefore == null || updatedAfter <= updatedBefore)
    }
}

@Serializable
data class GlobalClipboardItem(val text: String? = null, val html: String? = null,
    val uri: String? = null, val intent: String? = null) {
    init {
        require((text?.length ?: 0) <= GlobalClipboardLimits.TEXT_CHARS)
        require((html?.length ?: 0) <= 32768 && (uri?.length ?: 0) <= 4096 && (intent?.length ?: 0) <= 8192)
    }
}

object GlobalClipboardLimits {
    const val TEXT_CHARS = 65536
    const val HOT_ENTRIES = 500
    const val HOT_TEXT_CHARS = 2048
    const val HOT_BYTES = 4 * 1024 * 1024
    const val PAGE_SIZE = 50
    const val ENTRY_BYTES = 256 * 1024
    const val CAPTURE_BYTES = 128 * 1024
    const val IMAGE_BYTES = 2 * 1024 * 1024
    const val RESULT_BYTES = 512 * 1024
}

/** Clipboard IPC is independent of the rule-store generation. */
@Serializable
data class GlobalClipboardRequest(
    val operation: String = "list", val id: String = "", val ids: List<String> = emptyList(),
    val text: String = "", val label: String = "", val pinned: Boolean = false,
    val query: GlobalClipboardQuery = GlobalClipboardQuery(), val offset: Int = 0, val limit: Int = 30,
    val expectedGeneration: Long = -1, val settings: GlobalClipboardSettings? = null,
    val expectedEntryRevision: Long = -1, val expectedSettings: GlobalClipboardSettings? = null,
    val updatePinned: Boolean = false,
    val includePinned: Boolean = false, val keepPinnedFirst: Boolean = false,
    val undoToken: String = "", val image: String = "",
) {
    init {
        require(operation in setOf("list", "get", "add", "edit", "pin", "delete", "clear", "deduplicate", "settings", "copy", "stats"))
        require(expectedGeneration >= -1 && expectedEntryRevision >= -1)
        require(id.length <= 64 && ids.size <= 100 && ids.all { it.length <= 64 })
        require(text.length <= GlobalClipboardLimits.TEXT_CHARS && label.length <= 256)
        require(offset in 0..5100 && limit in 1..GlobalClipboardLimits.PAGE_SIZE)
        require(undoToken.length <= 64 && image.length <= DeviceInteractions.MAX_IMAGE_TEXT)
    }
}

@Serializable
data class GlobalClipboardReply(
    val entries: List<GlobalClipboardEntry> = emptyList(), val settings: GlobalClipboardSettings = GlobalClipboardSettings(),
    val generation: Long = 0, val totalCount: Int = 0, val pinnedCount: Int = 0, val matchedCount: Int = 0,
    val changedCount: Int = 0, val nextOffset: Int? = null, val undoToken: String = "",
    val error: String = "", val message: String = "", val action: String = "", val droppedCaptures: Long = 0,
)

/** Durable editor content stays out of Android SavedState and is never a published history row. */
@Serializable
data class GlobalClipboardEditorDraft(
    val original: GlobalClipboardEntry? = null,
    val text: String = "",
    val label: String = "",
    val pinned: Boolean = false,
    val syncSystem: Boolean = false,
) {
    init {
        require(text.length <= GlobalClipboardLimits.TEXT_CHARS && label.length <= 256)
    }
}
