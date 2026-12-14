package com.hewei.hukori.ui

import android.app.Application
import androidx.compose.ui.graphics.vector.PathParser
import com.hewei.hukori.ui.icons.IconRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class AssetIconsIndexTest {
    private fun sourceIconJson(family: String): File {
        val candidates = listOf(
            File("../dialog-ui/src/main/resources/icons/$family.json"),
            File("dialog-ui/src/main/resources/icons/$family.json"),
        )
        return checkNotNull(candidates.firstOrNull { it.isFile }) {
            "Missing source icon json for $family in ${candidates.map { it.absolutePath }}"
        }
    }

    @Test
    fun binaryIndexesArePackagedAndMatchAllSourceIcons() {
        for (family in listOf("material", "tabler")) {
            val binaryStream = IconRegistry::class.java.getResourceAsStream("/icons/$family.hki")
            assertNotNull("Expected generated binary index /icons/$family.hki on classpath", binaryStream)
            val rawBytes = binaryStream!!.use { it.readBytes() }
            assertTrue("Binary index header mismatch for $family", rawBytes.size > 16 && String(rawBytes, 0, 4) == "HKI1")

            val sourceMap = Json.parseToJsonElement(sourceIconJson(family).readText()).jsonObject
            val expectedNames = sourceMap.keys.sorted()
            val actualNames = IconRegistry.entries.filter { it.family == family }.map { it.name }
            assertEquals("Icon entry list mismatch for $family", expectedNames, actualNames)

            // Verify boundary and representative binary search hits produce exact vectors (not fallback).
            val probes = listOf(
                expectedNames.first(),
                expectedNames[expectedNames.size / 3],
                expectedNames[expectedNames.size / 2],
                expectedNames[(expectedNames.size * 2) / 3],
                expectedNames.last(),
            )
            for (name in probes) {
                val vector = IconRegistry.resolve("$family:$name")
                assertEquals("$family:$name", vector.name)
                assertTrue("Expected vector paths for $family:$name", vector.root.size > 0)
            }
        }
    }

    @Test
    fun inlineBoltIconMatchesMaterialJsonExactly() {
        val material = Json.parseToJsonElement(sourceIconJson("material").readText()).jsonObject
        val expectedPath = material.getValue("Bolt").jsonArray.single().jsonPrimitive.content
        val expectedNodes = PathParser().parsePathString(expectedPath).toNodes()

        val resolved = IconRegistry.resolve("material:Bolt")
        assertEquals("material:Bolt", resolved.name)
        val pathNode = resolved.root[0] as androidx.compose.ui.graphics.vector.VectorPath
        assertEquals(expectedNodes, pathNode.pathData)
    }
}
