package com.hewei.hukori.screentools.search.config


@kotlinx.serialization.Serializable
enum class EngineType {
    DIRECT_LINK,
    SHARE_TO_APP,
    SHARE_IMAGE_TO_APP,
    JUMP_TO_ACTIVITY,
    EXTERN_JUMP_LINK,

}

@kotlinx.serialization.Serializable
enum class SearchContentMode {
    TEXT,
    IMAGE,
    ASK
}

@kotlinx.serialization.Serializable
class SearchEngine {
    var tag: String = java.util.UUID.randomUUID().toString()
    var name: String? = null
    var engineType: EngineType = EngineType.DIRECT_LINK
    var icon: String? = null
    var iconType: IconType = IconType.OTHER
    var textIcon: String? = null
    var searchLink: String? = null
    var externJumpLink: String? = null
    var externJumpPackage: String? = null
    var targetPackage: String? = null
    var targetActivity: String? = null
    var useCustomTabs: Boolean = false
    var autoInputEnter: Boolean = true
    var showInSearchEngineList: Boolean = true

    // Dual-mode support: a text-mode engine can additionally share images to a dedicated target.
    var imageShareEnabled: Boolean = false
    var imageTargetPackage: String? = null
    var imageTargetActivity: String? = null
    var mixedContentMode: SearchContentMode = SearchContentMode.TEXT

    fun resolveContentMode(hasText: Boolean, hasImage: Boolean): SearchContentMode = when {
        engineType == EngineType.SHARE_IMAGE_TO_APP -> SearchContentMode.IMAGE
        !imageShareEnabled || !hasImage -> SearchContentMode.TEXT
        !hasText -> SearchContentMode.IMAGE
        else -> mixedContentMode
    }

    /**
     * True for pure image engines and for text engines with image share enabled.
     */
    fun supportsImageShare(): Boolean =
        engineType == EngineType.SHARE_IMAGE_TO_APP || imageShareEnabled

    /**
     * Package used by the image share flow: pure image engines reuse the main
     * target config, dual-mode engines use their dedicated image target.
     */
    fun imageShareTargetPackage(): String? =
        if (engineType == EngineType.SHARE_IMAGE_TO_APP) targetPackage else imageTargetPackage

    /**
     * Activity used by the image share flow, following [imageShareTargetPackage].
     */
    fun imageShareTargetActivity(): String? =
        if (engineType == EngineType.SHARE_IMAGE_TO_APP) targetActivity else imageTargetActivity

    fun toJson(format: Boolean = true): String {
        return codec.encodeToString(serializer(), this)
    }

    companion object {
        private val codec = kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true }
        fun validate(list: List<SearchEngine>) {
            require(list.size <= 128 && list.map { it.tag }.distinct().size == list.size) { "搜索引擎数量超限或身份重复" }
            list.forEach {
                require(it.tag.length in 1..128 && it.name.orEmpty().length <= 256 && it.textIcon.orEmpty().length <= 64)
                require(it.icon.orEmpty().length <= 4096 && it.searchLink.orEmpty().length <= 8192 && it.externJumpLink.orEmpty().length <= 8192)
                require(listOf(it.targetPackage, it.externJumpPackage, it.imageTargetPackage).all { value -> value.orEmpty().length <= 255 })
                require(listOf(it.targetActivity, it.imageTargetActivity).all { value -> value.orEmpty().length <= 512 })
            }
        }
        fun toModel(json: String): SearchEngine? {
            return runCatching { codec.decodeFromString(serializer(), json) }.getOrNull()
        }

        fun toJsonList(list: List<SearchEngine>): String {
            return codec.encodeToString(kotlinx.serialization.builtins.ListSerializer(serializer()), list)
        }

        fun toExportJsonList(list: List<SearchEngine>): String {
            return codec.encodeToString(kotlinx.serialization.builtins.ListSerializer(ExportPayload.serializer()), list.map { it.toExportPayload() })
        }

        fun toModelList(json: String): List<SearchEngine>? {
            return runCatching { codec.decodeFromString(kotlinx.serialization.builtins.ListSerializer(serializer()), json) }.getOrNull()
        }
    }

    private fun toExportPayload(): ExportPayload {
        val normalizedIconType = when {
            !targetPackage.isNullOrBlank() -> IconType.OTHER
            iconType == IconType.URI -> IconType.TEXT
            else -> iconType
        }
        val normalizedTextIcon = when {
            normalizedIconType == IconType.TEXT && !textIcon.isNullOrBlank() -> textIcon
            normalizedIconType == IconType.TEXT -> name?.trim()?.firstOrNull()?.toString() ?: ""
            else -> textIcon
        }
        return ExportPayload(
            name = name,
            engineType = engineType,
            iconType = normalizedIconType,
            textIcon = normalizedTextIcon,
            searchLink = searchLink,
            externJumpLink = externJumpLink,
            externJumpPackage = externJumpPackage,
            targetPackage = targetPackage,
            targetActivity = targetActivity,
            useCustomTabs = useCustomTabs,
            autoInputEnter = autoInputEnter,
            imageShareEnabled = imageShareEnabled,
            imageTargetPackage = imageTargetPackage,
            imageTargetActivity = imageTargetActivity,
            mixedContentMode = mixedContentMode
        )
    }

    @kotlinx.serialization.Serializable
    data class ExportPayload(
        val name: String?,
        val engineType: EngineType,
        val iconType: IconType,
        val textIcon: String?,
        val searchLink: String?,
        val externJumpLink: String?,
        val externJumpPackage: String?,
        val targetPackage: String?,
        val targetActivity: String?,
        val useCustomTabs: Boolean,
        val autoInputEnter: Boolean,
        val imageShareEnabled: Boolean = false,
        val imageTargetPackage: String? = null,
        val imageTargetActivity: String? = null,
        val mixedContentMode: SearchContentMode = SearchContentMode.TEXT
    )
}

@kotlinx.serialization.Serializable
enum class IconType { OTHER, TEXT, URI }
