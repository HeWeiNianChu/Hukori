package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.*
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Task-owned import/export files, never persisted paths supplied by a share manifest. */
data class GestureResource(val metadata:GestureMetadata,val file:File)
@Serializable data class GestureManifest(val format:String="hukori-package",val version:Int=1,
    val command:CommandShare,val gestures:List<GestureMetadata>,val dynamicDependencies:List<String> = emptyList())
data class GestureDependencies(val ids:Set<String>,val dynamic:List<String>)
object GestureReferences {
    fun collect(rules: List<RuleDefinition>, components: List<CapabilityDefinition>, resolve: (CapabilityRef) -> CapabilityDefinition): GestureDependencies {
        val ids = linkedSetOf<String>()
        val dynamic = linkedSetOf<String>()
        fun visit(node: ScriptNode) {
            if (node.provider == GestureCapabilities.PLAY) {
                val raw = (GestureCapabilities.values(node)["gestureId"] as? JsonPrimitive)?.content.orEmpty()
                if (GestureCapabilities.validId(raw)) ids += raw
                else dynamic += "${node.id}: ${raw.ifEmpty { "未配置的手势 ID" }}"
            }
        }
        val definitions = components.associateBy { it.key }
        fun resolved(rule: RuleDefinition): RuleDefinition = CapabilityRules.resolve(rule) { reference ->
            definitions[reference.key] ?: resolve(reference)
        }
        fun visitRule(rule: RuleDefinition) {
            val body = resolved(rule)
            NodeTree.walk(body.conditions + body.actions).forEach(::visit)
        }
        rules.forEach(::visitRule)
        // A standalone component can execute later. Resolve a role-correct default instance through
        // the same path as execution, including nested component arguments (not only child defaults).
        components.filter { it.script != null }.forEach { definition ->
            val instance = ScriptNode(component = CapabilityRef(definition.id, definition.version))
            val rule = when (definition.kind) {
                CapabilityKind.ACTION -> RuleDefinition(hook = null, actions = listOf(instance))
                CapabilityKind.CONDITION -> RuleDefinition(hook = null, conditions = listOf(instance), actions = emptyList())
                CapabilityKind.TRIGGER -> return@forEach
            }
            try { visitRule(rule) }
            catch (failure: IllegalArgumentException) { dynamic += "${definition.name}: 组件模板需要实例参数才能确定手势依赖" }
            catch (failure: IllegalStateException) { dynamic += "${definition.name}: 组件模板需要实例参数才能确定手势依赖" }
        }
        require(dynamic.size <= 512) { "动态手势依赖过多" }
        return GestureDependencies(ids, dynamic.toList())
    }

    /** Only known ID fields are rewritten. Scripts and dynamic references remain user data. */
    fun remap(preview: ImportPreview, ids: Map<String, String>): ImportPreview {
        if (ids.isEmpty()) return preview
        require(ids.all { GestureCapabilities.validId(it.key) && GestureCapabilities.validId(it.value) })
        val components = preview.components.associateBy { it.key }
        fun value(raw: JsonElement?): JsonElement? = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.let(ids::get)?.let(::JsonPrimitive) ?: raw
        fun fields(map: Map<String, JsonElement>, keys: Set<String>) = map.mapValues { (key, raw) -> if (key in keys) value(raw)!! else raw }
        fun parameters(definition: CapabilityDefinition?): Set<String> {
            val template = definition?.script ?: return emptySet()
            val keys = linkedSetOf<String>()
            NodeTree.walk(listOf(template)).forEach { node ->
                if (node.provider == GestureCapabilities.PLAY) {
                    val raw = ((node.configuration + node.boundParameters)["gestureId"] as? JsonPrimitive)?.content.orEmpty()
                    if (raw.startsWith("{{") && raw.endsWith("}}")) keys += raw.removeSurrounding("{{", "}}")
                    if (node === template) keys += "gestureId"
                }
            }
            return keys
        }
        val parameterKeys = components.mapValues { parameters(it.value) }
        fun node(original: ScriptNode, componentIds: Map<String, String>, depth: Int = 0): ScriptNode {
            require(depth <= 16)
            val nested = NodeTree.mapChildren(original) { child, _ -> node(child, componentIds, depth + 1) }
            val reference = nested.component
            val keys = if (nested.provider == GestureCapabilities.PLAY) setOf("gestureId") else emptySet()
            val boundKeys = keys + if (keys.isNotEmpty()) {
                val raw = (nested.configuration["gestureId"] as? JsonPrimitive)?.content.orEmpty()
                if (raw.startsWith("{{") && raw.endsWith("}}")) setOf(raw.removeSurrounding("{{", "}}")) else emptySet()
            } else emptySet()
            return nested.copy(configuration = fields(nested.configuration, keys), boundParameters = fields(nested.boundParameters, boundKeys),
                component = reference?.copy(id = componentIds[reference.key] ?: reference.id,
                    arguments = fields(reference.arguments, if (reference.id == "builtin.${GestureCapabilities.PLAY}") setOf("gestureId") else parameterKeys[reference.key].orEmpty())))
        }
        val bodies = components.mapValues { (key, definition) -> definition.copy(
            script = definition.script?.let { node(it, emptyMap()) },
            parameters = definition.parameters.map { parameter ->
                if (parameter.key in parameterKeys.getValue(key)) parameter.copy(defaultValue = value(parameter.defaultValue)!!) else parameter
            })
        }
        val changed = bodies.filter { (key, definition) -> definition != components.getValue(key) }.keys.toMutableSet()
        // Finite dependency closure: changed nested component references also create new template identities.
        for (step in 0 until components.size) {
            val parents = components.filter { (key, definition) -> key !in changed && definition.script?.let { script ->
                NodeTree.walk(listOf(script)).any { it.component?.key in changed }
            } == true }.keys
            if (parents.isEmpty()) break
            changed += parents
        }
        val componentIds = changed.associateWith { UUID.randomUUID().toString() }
        return preview.copy(
            rules = preview.rules.map { rule -> rule.copy(actions = rule.actions.map { node(it, componentIds) }, conditions = rule.conditions.map { node(it, componentIds) }) },
            components = preview.components.map { definition ->
                val body = bodies.getValue(definition.key)
                if (definition.key !in changed) body else body.copy(id = componentIds.getValue(definition.key), script = body.script?.let { node(it, componentIds) })
            },
            gestures = preview.gestures.map { resource -> resource.copy(metadata = resource.metadata.copy(id = ids[resource.metadata.id] ?: resource.metadata.id)) },
        )
    }
}

/** ZIP resources are opt-in by ID; all budgets use actual bytes, not untrusted ZIP sizes. */
object GesturePackage {
    private val json=Json(Wire.json){ignoreUnknownKeys=false}
    private const val MANIFEST="manifest.json"
    private const val MAX_RESOURCES=512
    fun write(output:OutputStream,command:CommandShare,resources:List<GestureResource>,dynamic:List<String> = emptyList()) {
        require(resources.size<=MAX_RESOURCES && resources.map{it.metadata.id}.distinct().size==resources.size)
        require(dynamic.size<=512 && dynamic.all{it.length<=1024})
        resources.forEach { it.metadata.validate() }
        val manifest=json.encodeToString(GestureManifest(command=command,gestures=resources.map{it.metadata},dynamicDependencies=dynamic)).toByteArray()
        require(manifest.size.toLong()+resources.sumOf{it.metadata.bytes}<=CommandTransfer.MAX_INPUT_BYTES)
        var compressed=0L
        val bounded=object:FilterOutputStream(output) {
            override fun write(b:Int){require(++compressed<=CommandTransfer.MAX_INPUT_BYTES);out.write(b)}
            override fun write(b:ByteArray,o:Int,n:Int){compressed+=n;require(compressed<=CommandTransfer.MAX_INPUT_BYTES);out.write(b,o,n)}
        }
        ZipOutputStream(bounded).use { zip->
            zip.putNextEntry(ZipEntry(MANIFEST));zip.write(manifest);zip.closeEntry()
            resources.forEach { r->r.metadata.validate();require(r.file.length()==r.metadata.bytes)
                zip.putNextEntry(ZipEntry("gestures/${r.metadata.id}.hkg"))
                val digest=MessageDigest.getInstance("SHA-256")
                val count=DigestInputStream(r.file.inputStream().buffered(),digest).use{copyBounded(it,zip,r.metadata.bytes)}
                require(count==r.metadata.bytes){"分享期间手势大小发生变化"}
                require(digest.digest().joinToString(""){"%02x".format(it)}==r.metadata.sha256){"分享期间手势发生变化"};zip.closeEntry()
            }
        }
    }
    fun read(input:InputStream,directory:File):ImportPreview {
        check(directory.isDirectory || directory.mkdirs())
        val archive=File.createTempFile("hukori-share-",".zip",directory)
        val resources=mutableListOf<GestureResource>();val created=mutableListOf<File>()
        try {
            archive.outputStream().use{out->copyBounded(input,out,CommandTransfer.MAX_INPUT_BYTES.toLong())}
            ZipInputStream(archive.inputStream().buffered()).use { zip->
                val header=zip.nextEntry ?: error("分享包为空");require(header.name==MANIFEST && !header.isDirectory){"分享包缺少首个 manifest"}
                val bytes=ByteArrayOutputStream();var expanded=copyBounded(zip,bytes,CommandTransfer.MAX_INPUT_BYTES.toLong())
                val text=bytes.toString("UTF-8");DictionaryValues.checkJsonDepth(text,128)
                val manifest=json.decodeFromString<GestureManifest>(text)
                require(manifest.format=="hukori-package" && manifest.version==1){"分享包版本不受支持"}
                require(manifest.gestures.size<=MAX_RESOURCES && manifest.gestures.map{it.id}.distinct().size==manifest.gestures.size)
                require(manifest.dynamicDependencies.size<=512 && manifest.dynamicDependencies.all{it.length<=1024})
                manifest.gestures.forEach{it.validate()}
                val expected=manifest.gestures.associateBy{"gestures/${it.id}.hkg"};val seen=hashSetOf<String>()
                while(true) {
                    val entry=zip.nextEntry ?: break
                    require(!entry.isDirectory && seen.add(entry.name)) { "分享包条目重复或无效" }
                    val metadata=expected[entry.name] ?: error("分享包包含未声明的资源或非法路径")
                    val file=File.createTempFile("hukori-import-",".hkg",directory);created+=file
                    val count=file.outputStream().use { copyBounded(zip,it,minOf(metadata.bytes,CommandTransfer.MAX_INPUT_BYTES-expanded)) }
                    expanded+=count;require(count==metadata.bytes && expanded<=CommandTransfer.MAX_INPUT_BYTES)
                    val digest=MessageDigest.getInstance("SHA-256")
                    val summary=DigestInputStream(file.inputStream().buffered(),digest).use(GestureCodec::validate)
                    require(digest.digest().joinToString(""){"%02x".format(it)}==metadata.sha256){"手势资源摘要不符"}
                    require(summary==GestureSummary(metadata.geometry,metadata.durationMs,metadata.samples,metadata.events,metadata.segments,metadata.reason,metadata.truncated))
                    resources+=GestureResource(metadata,file)
                }
                require(seen==expected.keys){"分享包缺少手势资源"}
                return CommandTransfer.parse(json.encodeToString(manifest.command)).copy(gestures=resources.toList(),dynamicGestures=manifest.dynamicDependencies)
            }
        } catch(t:Throwable){created.forEach{it.delete()};throw t}finally{archive.delete()}
    }
    private fun copyBounded(input:InputStream,out:OutputStream,limit:Long):Long {
        val buffer=ByteArray(32768);var count=0L
        while(true){val n=input.read(buffer);if(n<0)break;require(n>0);count+=n;require(count<=limit){"分享包超过64MiB或声明资源大小"};out.write(buffer,0,n)}
        return count
    }
    fun discard(preview:ImportPreview?) { preview?.gestures?.forEach{it.file.delete()} }
}
