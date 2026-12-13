package com.hewei.hukori.ui.icons

import android.util.LruCache
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap
import com.hewei.hukori.artwork.legacy.MiuixIcons
import com.hewei.hukori.artwork.legacy.extended.Layers

/** Vector data only, with a small bounded cache; no icon UI dependency or eager vector allocation. */
internal object AssetIcons {
    private val common = mapOf(
        "Code" to listOf("M8.7 15.9 4.8 12l3.9-3.9a.984.984 0 0 0 0-1.4.984.984 0 0 0-1.4 0l-4.59 4.59a.996.996 0 0 0 0 1.41l4.59 4.6c.39.39 1.01.39 1.4 0a.984.984 0 0 0 0-1.4zm6.6 0 3.9-3.9-3.9-3.9a.984.984 0 0 1 0-1.4.984.984 0 0 1 1.4 0l4.59 4.59c.39.39.39 1.02 0 1.41l-4.59 4.6a.984.984 0 0 1-1.4 0 .984.984 0 0 1 0-1.4z"),
        "Terminal" to listOf("M20 4H4a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h16c1.1 0 2-.9 2-2V6a2 2 0 0 0-2-2zm0 14H4V8h16v10zm-8-2c0-.55.45-1 1-1h4c.55 0 1 .45 1 1s-.45 1-1 1h-4c-.55 0-1-.45-1-1zM6.79 9.71a.996.996 0 0 1 1.41 0l2.59 2.59c.39.39.39 1.02 0 1.41L8.2 16.3a.996.996 0 1 1-1.41-1.41L8.67 13l-1.88-1.88a.996.996 0 0 1 0-1.41z"),
    )
    private val sets = ConcurrentHashMap<String,JsonObject>()
    private fun data(family: String): JsonObject = sets.getOrPut(family) {
        val text = checkNotNull(javaClass.getResourceAsStream("/icons/$family.json")).bufferedReader().use { it.readText() }
        Json.parseToJsonElement(text).jsonObject
    }
    private val cache = LruCache<String,ImageVector>(160)
    fun entries(family: String): List<IconEntry> = data(family).keys.sorted().map { name -> IconEntry("$family:$name",name,family) { vector(family,name) } }
    @Synchronized fun vector(family: String,name: String): ImageVector {
        val key = "$family:$name"
        cache[key]?.let { return it }
        val paths: List<String> = if(family == "material" && name in common) common.getValue(name) else data(family)[name]?.jsonArray?.map { it.jsonPrimitive.content } ?: return MiuixIcons.Layers
        return ImageVector.Builder(key,24.dp,24.dp,24f,24f).apply {
            paths.forEach { value -> addPath(pathData = PathParser().parsePathString(value).toNodes(),
                fill = if(family == "material") SolidColor(Color.Black) else null,
                stroke = if(family == "tabler") SolidColor(Color.Black) else null,
                strokeLineWidth = 2f,strokeLineCap = StrokeCap.Round,strokeLineJoin = StrokeJoin.Round) }
        }.build().also { cache.put(key,it) }
    }
}
