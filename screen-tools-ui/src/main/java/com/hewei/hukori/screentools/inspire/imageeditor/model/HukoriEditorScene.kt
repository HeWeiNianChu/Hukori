package com.hewei.hukori.screentools.inspire.imageeditor.model

import com.hewei.hukori.model.ScreenToolImageLimits
import com.hewei.hukori.screentools.inspire.imageeditor.state.HukoriEditorLimits
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

/** Immutable render request. Live/background acquisition and encoding remain separate operations. */
@Serializable data class HukoriEditorScene(
    val version: Int = 1,
    val sourceId: String? = null,
    val width: Int,
    val height: Int,
    val actions: List<EditAction> = emptyList(),
    val crop: Crop? = null,
    val rotation: Int = 0,
    val scale: Float = 1f,
) {
    @Serializable data class Crop(val left: Int,val top: Int,val right: Int,val bottom: Int)
    fun validate() {
        require(version==1 && (sourceId==null || sourceId.matches(Regex("[a-f0-9-]{36}"))))
        ScreenToolImageLimits.bytes(width,height)
        require(rotation in setOf(0,90,180,270) && scale.isFinite() && scale in .1f..4f)
        val rotatedWidth = if (rotation in setOf(90, 270)) height else width
        val rotatedHeight = if (rotation in setOf(90, 270)) width else height
        crop?.let { require(it.left>=0 && it.top>=0 && it.right>it.left && it.bottom>it.top && it.right<=rotatedWidth && it.bottom<=rotatedHeight) }
        val outputWidth = crop?.let { it.right-it.left } ?: rotatedWidth
        val outputHeight = crop?.let { it.bottom-it.top } ?: rotatedHeight
        ScreenToolImageLimits.bytes(maxOf(1,(outputWidth*scale).roundToInt()),maxOf(1,(outputHeight*scale).roundToInt()))
        HukoriEditorLimits().check(actions,emptyList())
    }
}
