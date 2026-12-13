package com.hewei.hukori.screentools.inspire.imageeditor.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

@Serializable data class EditorPoint(
    val x: Float,
    val y: Float,
)

@Serializable sealed interface EditAction {
    val id: String

    @Serializable @SerialName("DOODLE") data class Doodle(
        override val id: String,
        val points: List<EditorPoint>,
        val color: Int,
        val strokeWidth: Float,
        val isEraser: Boolean = false,
    ) : EditAction

    @Serializable @SerialName("SHAPE") data class Shape(
        override val id: String,
        @SerialName("shapeType") val type: ShapeType,
        val start: EditorPoint,
        val end: EditorPoint,
        val color: Int,
        val strokeWidth: Float,
    ) : EditAction

    @Serializable @SerialName("TEXT") data class Text(
        override val id: String,
        val text: String,
        val anchor: EditorPoint,
        val color: Int,
        val textSize: Float,
    ) : EditAction

    @Serializable @SerialName("MOSAIC") data class Mosaic(
        override val id: String,
        val points: List<EditorPoint>,
        val strokeWidth: Float,
    ) : EditAction
}

@Serializable enum class ShapeType {
    RECTANGLE,
    ROUNDED_RECTANGLE,
    OVAL,
    LINE,
    ARROW,
    DIAMOND,
    TRIANGLE,
}
