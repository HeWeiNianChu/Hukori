package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class GesturePackageTest {
    private fun play(id: String) = ScriptNode(provider = GestureCapabilities.PLAY, configuration = mapOf("gestureId" to JsonPrimitive(id)))
    private fun resource(dir: File, id: String = "gesture-a"): GestureResource {
        val file = File.createTempFile("hukori-fixture-", ".hkg", dir)
        GestureCodec.Writer(file.outputStream()).use { writer ->
            writer.append(GesturePacket.Geometry(GestureGeometry(100, 200, 0)))
            val down = GestureMotion(0, 0, listOf(GesturePointer(0, 1)), listOf(GestureSample(0, listOf(GestureCoords(10f, 20f)))))
            writer.append(GesturePacket.Motion(down)); writer.append(GesturePacket.Motion(down.copy(action = 1)))
            writer.append(GesturePacket.End("STOPPED", false))
        }
        return GestureResource(GestureMetadata(id, "测试", MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) },
            file.length(), 0, 2, 2, 1, GestureGeometry(100, 200, 0), 0), file)
    }
    private fun archive(manifest: GestureManifest, entries: List<Pair<String, ByteArray>>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json")); zip.write(Wire.json.encodeToString(manifest).toByteArray()); zip.closeEntry()
            entries.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
        }
    }.toByteArray()
    private fun lookup(ref: CapabilityRef) = requireNotNull(BuiltinCapabilities.find(ref.id, ref.version))

    @Test fun portablePackageCarriesOnlyDeclaredResourcesAndLegacyJsonStillWorks() {
        val dir = Files.createTempDirectory("hukori-share-test-").toFile(); val imports = File(dir, "imports").apply { mkdirs() }
        try {
            val resource = resource(dir); val rule = RuleDefinition(hook = null, actions = listOf(play(resource.metadata.id)))
            val old = CommandTransfer.export(listOf(rule)); assertTrue(CommandTransfer.parse(old).gestures.isEmpty())
            val output = ByteArrayOutputStream()
            GesturePackage.write(output, Wire.json.decodeFromString(old), listOf(resource), listOf("dynamic reference"))
            val preview = GesturePackage.read(output.toByteArray().inputStream(), imports)
            assertTrue(preview.canImport); assertEquals(resource.metadata, preview.gestures.single().metadata)
            assertArrayEquals(resource.file.readBytes(), preview.gestures.single().file.readBytes())
            assertEquals(listOf("dynamic reference"), preview.dynamicGestures)
            val materialized = CommandTransfer.materialize(preview)
            assertNotEquals(rule.id, materialized.rules.single().id); assertEquals(preview.gestures, materialized.gestures)
            GesturePackage.discard(preview); assertTrue(imports.listFiles()!!.isEmpty())
        } finally { dir.deleteRecursively() }
    }
    @Test fun wallpaperImagesSurviveGesturePackagingMaterializationAndIdConflictRemap() {
        val dir = Files.createTempDirectory("hukori-mixed-assets-").toFile()
        try {
            val gesture = resource(dir)
            val bytes = byteArrayOf(1, 2, 3, 4)
            val hash = WallpaperAction.hash(bytes)
            val image = ImageAsset(hash, java.util.Base64.getEncoder().encodeToString(bytes))
            val wallpaper = WallpaperAction.withSpec(ScriptNode(provider = WallpaperAction.PROVIDER),
                WallpaperSpec(WallpaperAction.ASSET_PREFIX + hash))
            val rule = RuleDefinition(hook = null, actions = listOf(play(gesture.metadata.id), wallpaper))
            val command = Wire.json.decodeFromString<CommandShare>(CommandTransfer.export(listOf(rule), images = listOf(image)))
            val output = ByteArrayOutputStream()
            GesturePackage.write(output, command, listOf(gesture))
            val preview = GesturePackage.read(output.toByteArray().inputStream(), File(dir, "imports"))
            try {
                val imported = GestureReferences.remap(CommandTransfer.materialize(preview), mapOf(gesture.metadata.id to "remapped-gesture"))
                assertTrue(imported.canImport)
                assertNotEquals(rule.id, imported.rules.single().id)
                assertEquals(listOf(image), imported.images)
                assertArrayEquals(bytes, WallpaperAction.decodeAsset(imported.images.single()))
                assertEquals(setOf(hash), WallpaperAction.references(imported.rules))
                assertEquals("remapped-gesture", imported.gestures.single().metadata.id)
                assertEquals(setOf("remapped-gesture"), GestureReferences.collect(imported.rules, imported.components, ::lookup).ids)
                assertArrayEquals(gesture.file.readBytes(), imported.gestures.single().file.readBytes())
            } finally { GesturePackage.discard(preview) }
            assertTrue(File(dir, "imports").listFiles()!!.isEmpty())
        } finally { dir.deleteRecursively() }
    }
    @Test fun corruptMissingUndeclaredAndDuplicateEntriesDoNotLeakPartialFiles() {
        val dir = Files.createTempDirectory("hukori-share-invalid-").toFile(); val imports = File(dir, "imports").apply { mkdirs() }
        try {
            val a = resource(dir, "a"); val b = resource(dir, "b")
            val command = CommandShare(rules = listOf(RuleDefinition(hook = null, actions = listOf(play("a")))))
            val manifest = GestureManifest(command = command, gestures = listOf(a.metadata))
            val bytes = a.file.readBytes()
            val variants = listOf(
                archive(manifest, emptyList()),
                archive(manifest, listOf("../a.hkg" to bytes)),
                archive(manifest.copy(gestures = listOf(a.metadata.copy(sha256 = "0".repeat(64)))), listOf("gestures/a.hkg" to bytes)),
                archive(manifest, listOf("gestures/a.hkg" to bytes.dropLast(1).toByteArray())),
                archive(manifest.copy(gestures = listOf(a.metadata.copy(bytes = a.metadata.bytes + 1))), listOf("gestures/a.hkg" to bytes)),
                archive(manifest.copy(gestures = listOf(a.metadata, b.metadata)), listOf("gestures/a.hkg" to bytes, "gestures/b.hkg" to b.file.readBytes())).let { raw ->
                    // ZIP entry names are not covered by payload CRC; create an actual duplicate for the decoder.
                    val from = "gestures/b.hkg".toByteArray(); val to = "gestures/a.hkg".toByteArray()
                    for (i in 0..raw.size - from.size) if (from.indices.all { raw[i + it] == from[it] }) to.copyInto(raw, i)
                    raw
                },
            )
            variants.forEach { raw ->
                assertThrows(Exception::class.java) { GesturePackage.read(raw.inputStream(), imports) }
                assertTrue("partial import retained", imports.listFiles()!!.isEmpty())
            }
            assertThrows(Exception::class.java) { GesturePackage.write(ByteArrayOutputStream(), command, listOf(a, a)) }
            assertThrows(Exception::class.java) { GesturePackage.write(ByteArrayOutputStream(), command, listOf(a.copy(metadata = a.metadata.copy(bytes = CommandTransfer.MAX_INPUT_BYTES.toLong() + 1)))) }
        } finally { dir.deleteRecursively() }
    }
    @Test fun staticNestedAndInstanceReferencesAreIncludedWithoutEvaluatingExpressions() {
        val component = GestureCapabilities.definitions.single { it.script!!.provider == GestureCapabilities.PLAY }.copy(id = "custom.gesture",
            script = play("{{chosen}}"), parameters = listOf(ParameterField("chosen", "手势", defaultValue = JsonPrimitive("default-id"))))
        val nested = FlowCapabilities.withSpec(ScriptNode(provider = FlowCapabilities.IF), FlowSpec(branches = listOf(
            FlowBranch(condition = FlowCondition(node = ScriptNode(source = "true")), block = FlowBlock(actions = listOf(play("nested-id"), play("{runtimeId}")))))))
        val rule = RuleDefinition(hook = null, actions = listOf(nested, ScriptNode(component = CapabilityRef(component.id, component.version,
            mapOf("chosen" to JsonPrimitive("instance-id"))))))
        val dependencies = GestureReferences.collect(listOf(rule), listOf(component)) { if (it.id == component.id) component else lookup(it) }
        assertEquals(setOf("nested-id", "instance-id", "default-id"), dependencies.ids)
        assertEquals(1, dependencies.dynamic.size); assertTrue(dependencies.dynamic.single().contains("{runtimeId}"))
    }
    @Test fun conflictingIdsRemapTemplatesInstancesAndNestedNodesButNeverScriptsOrTriggers() {
        val component = GestureCapabilities.definitions.single { it.script!!.provider == GestureCapabilities.PLAY }.copy(id = "custom.gesture",
            script = play("{{chosen}}"), parameters = listOf(ParameterField("chosen", "手势", defaultValue = JsonPrimitive("old-id"))))
        val trigger = BuiltinCapabilities.definitions.first { it.kind == CapabilityKind.TRIGGER }.copy(id = "custom.trigger")
        val nested = FlowCapabilities.withSpec(ScriptNode(provider = FlowCapabilities.IF), FlowSpec(branches = listOf(FlowBranch(
            condition = FlowCondition(node = ScriptNode(source = "true")), block = FlowBlock(actions = listOf(play("old-id"), play("{dynamic}"), ScriptNode(source = "'old-id'")))))))
        val rule = RuleDefinition(hook = null, triggers = listOf(TriggerInstance(component = CapabilityRef(trigger.id, trigger.version))),
            actions = listOf(nested, ScriptNode(component = CapabilityRef(component.id, component.version, mapOf("chosen" to JsonPrimitive("old-id"))))))
        val preview = ImportPreview("test", listOf(rule), components = listOf(component, trigger), dynamicGestures = listOf("{dynamic}"))
        val mapped = GestureReferences.remap(preview, mapOf("old-id" to "new-id"))
        val changed = mapped.components.single { it.script?.provider == GestureCapabilities.PLAY }
        assertNotEquals(component.id, changed.id)
        assertEquals(JsonPrimitive("new-id"), changed.parameters.single().defaultValue)
        assertEquals(trigger, mapped.components.single { it.kind == CapabilityKind.TRIGGER })
        assertEquals(rule.triggers, mapped.rules.single().triggers)
        val instance = mapped.rules.single().actions.last().component!!
        assertEquals(changed.id, instance.id); assertEquals(JsonPrimitive("new-id"), instance.arguments["chosen"])
        val nodes = NodeTree.walk(mapped.rules.single().actions)
        assertTrue(nodes.any { it.source == "'old-id'" }); assertTrue(nodes.any { it.configuration["gestureId"] == JsonPrimitive("{dynamic}") })
        assertEquals(listOf("{dynamic}"), mapped.dynamicGestures)
        assertEquals(setOf("new-id"), GestureReferences.collect(mapped.rules, mapped.components) { ref -> mapped.components.single { it.key == ref.key } }.ids)
    }
    @Test fun standaloneNestedComponentsIncludeOverridesAndRemapTheirDependencies() {
        val child = GestureCapabilities.definitions.single { it.script!!.provider == GestureCapabilities.PLAY }.copy(
            id = "custom.gesture.child", script = play("{{chosen}}"),
            parameters = listOf(ParameterField("chosen", "手势", defaultValue = JsonPrimitive("default-id"))))
        val nested = ScriptNode(component = CapabilityRef(child.id, child.version, mapOf("chosen" to JsonPrimitive("instance-id"))))
        val parent = CapabilityDefinition(id = "custom.gesture.parent", name = "嵌套手势", script = FlowCapabilities.withSpec(
            ScriptNode(provider = FlowCapabilities.IF), FlowSpec(branches = listOf(FlowBranch(
                condition = FlowCondition(node = ScriptNode(source = "true")), block = FlowBlock(actions = listOf(nested)))))))
        val components = listOf(parent, child)
        val dependencies = GestureReferences.collect(emptyList(), components, ::lookup)
        assertEquals(setOf("instance-id", "default-id"), dependencies.ids)
        assertTrue(dependencies.dynamic.isEmpty())
        val mapped = GestureReferences.remap(ImportPreview("test", emptyList(), components = components),
            mapOf("instance-id" to "new-instance", "default-id" to "new-default"))
        val mappedParent = mapped.components.single { it.name == parent.name }
        val mappedChild = mapped.components.single { it.name == child.name }
        assertNotEquals(parent.id, mappedParent.id); assertNotEquals(child.id, mappedChild.id)
        val reference = NodeTree.walk(listOf(requireNotNull(mappedParent.script))).single { it.component != null }.component!!
        assertEquals(mappedChild.id, reference.id); assertEquals(JsonPrimitive("new-instance"), reference.arguments["chosen"])
        assertEquals(setOf("new-instance", "new-default"), GestureReferences.collect(emptyList(), mapped.components, ::lookup).ids)
    }
    @Test fun standardAndTemplateParametersKeepRolesAndStrictActiveBranchValidation() {
        GestureCapabilities.definitions.forEach(CapabilityRules::validate)
        val body = play("{{chosen}}").copy(boundParameters = mapOf("chosen" to JsonPrimitive("gesture-id")))
        assertEquals("gesture-id", GestureCapabilities.parse(body).gestureId)
        assertEquals(GestureCapabilities.STOP, GestureCapabilities.parse(ScriptNode(provider = GestureCapabilities.STOP,
            configuration = mapOf("name" to JsonPrimitive(""), "speed" to JsonPrimitive("bad"), "showTrace" to JsonObject(emptyMap())))).provider)
        assertThrows(Exception::class.java) { GestureCapabilities.parse(play("a").copy(configuration = mapOf("gestureId" to JsonObject(emptyMap())))) }
        assertThrows(Exception::class.java) { Wire.validateRule(RuleDefinition(hook = null, conditions = listOf(play("a")))) }
        assertThrows(Exception::class.java) { Wire.validateRule(RuleDefinition(hook = null, actions = listOf(ScriptNode(provider = GestureCapabilities.RECORDING)))) }
    }
    @Test fun maximumMultiPointerHistoryFitsOneBoundedPacket() {
        val motion = GestureMotion(2, 0, (0..31).map { GesturePointer(it, 1) }, (0..255).map { at ->
            GestureSample(at.toLong(), (0..31).map { GestureCoords(it.toFloat(), at.toFloat()) })
        })
        val packet = GesturePacket.Motion(motion); val bytes = GestureCodec.encode(packet)
        assertTrue(bytes.size > 256 * 1024); assertTrue(bytes.size <= GestureLimits.PACKET_BYTES)
        assertTrue(motion.retainedBytes <= GestureLimits.QUEUE_BYTES); assertEquals(packet, GestureCodec.decode(bytes))
    }
}
