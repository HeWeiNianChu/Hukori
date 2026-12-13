package com.hewei.hukori.screentools

import com.hewei.hukori.model.Wire
import com.hewei.hukori.screentools.inspire.imageeditor.model.*
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class HukoriEditorSceneTest {
    @Test fun wireRetainsEveryEditTypeAndExactUnicodeWithoutPassingBitmapObjects() {
        val scene=HukoriEditorScene(width=100,height=100,actions=listOf(
            EditAction.Doodle("d",listOf(EditorPoint(1f,2f)),0,8f),
            EditAction.Doodle("e",listOf(EditorPoint(1f,2f)),0,8f,true),
            EditAction.Shape("s",ShapeType.DIAMOND,EditorPoint(1f,2f),EditorPoint(3f,4f),0,2f),
            EditAction.Mosaic("m",listOf(EditorPoint(1f,2f)),20f),
            EditAction.Text("t","应弦👨‍👩‍👧‍👦\nABC",EditorPoint(1f,2f),0,16f),
        ))
        scene.validate();assertEquals(scene,Wire.json.decodeFromString<HukoriEditorScene>(Wire.json.encodeToString(scene)))
    }
    @Test fun everyShapeKeepsItsKindSeparateFromThePolymorphicDiscriminator() {
        ShapeType.entries.forEach { kind ->
            val scene = HukoriEditorScene(width = 100, height = 100, actions = listOf(
                EditAction.Shape("shape", kind, EditorPoint(2f, 3f), EditorPoint(40f, 50f), -1, 3f),
            ))
            val encoded = Wire.json.encodeToString(scene)
            assertTrue(encoded, encoded.contains("\"type\":\"SHAPE\""))
            assertTrue(encoded, encoded.contains("\"shapeType\":\"${kind.name}\""))
            assertEquals(scene, Wire.json.decodeFromString<HukoriEditorScene>(encoded))
        }
    }
    @Test fun longestAdmittedHistoryUsesTheSceneFdBudgetInsteadOfTheSmallControlParcel() {
        val points = List(32_768) { index ->
            EditorPoint((index - 16_384) * 17.2137f, (16_384 - index) * 15.8127f)
        }
        val actions = (0 until 8).map { index -> EditAction.Doodle("stroke-$index", points, -1, 16f) } +
            EditAction.Text("text", "\u0001".repeat(65_536), EditorPoint(1f, 2f), -1, 24f)
        val scene = HukoriEditorScene(width = 100, height = 100, actions = actions)
        scene.validate()
        val encoded = Wire.json.encodeToString(scene)
        assertTrue(encoded.toByteArray().size > com.hewei.hukori.model.ScreenToolWorkerProtocol.MAX_PAYLOAD_BYTES)
        assertTrue(encoded.toByteArray().size <= com.hewei.hukori.model.ScreenToolWorkerProtocol.MAX_SCENE_BYTES)
        assertEquals(scene, Wire.json.decodeFromString<HukoriEditorScene>(encoded))
    }
    @Test fun overflowingScaleCoordinatesAndForeignPathAreRejectedBeforeAllocatingPixels() {
        assertThrows(IllegalArgumentException::class.java) { HukoriEditorScene(width=4000,height=2000,scale=4f).validate() }
        assertThrows(IllegalArgumentException::class.java) { HukoriEditorScene(width=100,height=100,sourceId="../../user-photo").validate() }
        assertThrows(IllegalArgumentException::class.java) { HukoriEditorScene(width=100,height=100,scale=Float.NaN).validate() }
    }
}
