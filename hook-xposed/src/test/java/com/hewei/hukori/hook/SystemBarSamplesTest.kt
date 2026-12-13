package com.hewei.hukori.hook

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File
import java.lang.reflect.Method

/** Runs production member selection on metadata-only classes. No sample method body is executed. */
class SystemBarSamplesTest {
    private class MetadataLoader(val row: JsonObject, parent: ClassLoader) : ClassLoader(parent) {
        val classes = row.getValue("classes").jsonObject
        val parents = row.getValue("parents").jsonObject
        val traits = row["traits"]?.jsonObject.orEmpty()
        val absent = linkedSetOf<String>()
        private fun key(name: String) = "L${name.replace('.', '/')};"
        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(this) {
            findLoadedClass(name)?.let { return@synchronized it }
            if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("kotlin.") ||
                name in setOf("android.os.Handler", "android.util.SparseArray", "android.graphics.Rect"))
                return@synchronized super.loadClass(name, resolve)
            val members = classes[key(name)]?.jsonArray
            if (members == null) {
                // Missing evidence stays missing. Optional alternative owners must not be invented.
                absent += name
            }
            val parentName = parents[key(name)]?.jsonPrimitive?.contentOrNull?.let { it.removePrefix("L").removeSuffix(";") }
                ?: "java/lang/Object"
            val trait = traits[key(name)]?.jsonObject
            val interfaceType = (trait?.get("access")?.jsonPrimitive?.int ?: 0) and Opcodes.ACC_INTERFACE != 0
            val interfaces = trait?.get("interfaces")?.jsonArray?.map { it.jsonPrimitive.content.removePrefix("L").removeSuffix(";") }?.toTypedArray()
            val writer = ClassWriter(0)
            writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or (if (interfaceType) Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT else Opcodes.ACC_SUPER),
                name.replace('.', '/'), null, if (interfaceType) "java/lang/Object" else parentName, interfaces)
            members?.forEach { item ->
                val signature = item.jsonPrimitive.content
                if (':' in signature && '(' !in signature) {
                    val fieldName = signature.substringBefore(':'); val descriptor = signature.substringAfter(':')
                    val access = trait?.get("members")?.jsonObject?.get(signature)?.jsonPrimitive?.int
                    val static = if (access != null) access and Opcodes.ACC_STATIC != 0 else fieldName in setOf("NO_CUTOUT", "sDependency", "TYPE_TOP_BAR")
                    writer.visitField(Opcodes.ACC_PUBLIC or (if (static) Opcodes.ACC_STATIC else 0), fieldName, descriptor, null, null).visitEnd()
                } else if ('(' in signature && !signature.startsWith("<clinit>")) {
                    val methodName = signature.substringBefore('('); val descriptor = signature.substringAfter(methodName)
                    val constructor = methodName == "<init>"
                    if (interfaceType && constructor) return@forEach
                    val access = trait?.get("members")?.jsonObject?.get(signature)?.jsonPrimitive?.int
                    val static = if (access != null) access and Opcodes.ACC_STATIC != 0 else methodName in setOf("toPublicType", "asWindowOrNull", "getInstance")
                    val method = writer.visitMethod(Opcodes.ACC_PUBLIC or (if (static) Opcodes.ACC_STATIC else 0) or
                        (if (interfaceType && !static) Opcodes.ACC_ABSTRACT else 0), methodName, descriptor, null, null)
                    if (!interfaceType || static) {
                        method.visitCode()
                        if (constructor) {
                            method.visitVarInsn(Opcodes.ALOAD, 0)
                            method.visitMethodInsn(Opcodes.INVOKESPECIAL, parentName, "<init>", "()V", false)
                        }
                        val result = Type.getReturnType(descriptor)
                        when (result.sort) {
                            Type.VOID -> method.visitInsn(Opcodes.RETURN)
                            Type.LONG -> { method.visitInsn(Opcodes.LCONST_0); method.visitInsn(Opcodes.LRETURN) }
                            Type.FLOAT -> { method.visitInsn(Opcodes.FCONST_0); method.visitInsn(Opcodes.FRETURN) }
                            Type.DOUBLE -> { method.visitInsn(Opcodes.DCONST_0); method.visitInsn(Opcodes.DRETURN) }
                            Type.OBJECT, Type.ARRAY -> { method.visitInsn(Opcodes.ACONST_NULL); method.visitInsn(Opcodes.ARETURN) }
                            else -> { method.visitInsn(Opcodes.ICONST_0); method.visitInsn(Opcodes.IRETURN) }
                        }
                        method.visitMaxs(4, Type.getArgumentTypes(descriptor).sumOf { it.size } + if (static) 0 else 1)
                    }
                    method.visitEnd()
                }
            }
            writer.visitEnd()
            val bytes = writer.toByteArray()
            defineClass(name, bytes, 0, bytes.size).also { if (resolve) resolveClass(it) }
        }
    }
    @Test fun actualAdaptersAgainstAvailableSampleDeclarations() {
        val report = File("build/reports/system-bar-sample-members.json")
        report.delete() // A skipped run must not leave a previous run looking current.
        val location = System.getenv("HUKORI_BAR_SAMPLE_METADATA")
        assumeTrue("Set HUKORI_BAR_SAMPLE_METADATA to the offline declaration inventory", !location.isNullOrBlank())
        val input = File(requireNotNull(location))
        assertTrue("Configured sample metadata is missing: $input", input.isFile)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(input.readBytes())
            .joinToString("") { "%02x".format(it) }
        val rows = Json.parseToJsonElement(input.readText()).jsonArray
        val regressions = ArrayList<String>()
        val reports = rows.map { value ->
            val row = value.jsonObject
            assertTrue("Ambiguous sample inputs: ${row.getValue("sample")}", row.getValue("ambiguous").jsonArray.isEmpty())
            val loader = MetadataLoader(row, javaClass.classLoader!!)
            val results = listOf("windows", "systemui", "ime").map { domain ->
                var selected = emptyMap<String, Method>()
                val members = SystemBarMembers(loader, { selected = it; it }, { name ->
                    "L${name.replace('.', '/')};" in loader.classes || name.startsWith("java.")
                })
                val result = runCatching {
                    when (domain) {
                        "windows" -> SystemBarWindowBindings(members).also { it.controlTarget?.let(SystemBarTargetContract::check) }
                        "systemui" -> SystemBarUiBindings(members)
                        else -> SystemBarIme.Bindings(members).also { if (it.flags == null) it.requireNoRenderer(); members.verifyHooks() }
                    }
                }
                val expectedMissing = when (domain) {
                    "windows" -> "Lcom/android/server/wm/WindowManagerService;" !in loader.classes
                    "systemui" -> "Lcom/android/systemui/Dependency;" !in loader.classes
                    else -> "Lcom/android/server/inputmethod/InputMethodManagerService;" !in loader.classes
                }
                if (result.isFailure && !expectedMissing) regressions += "${row.getValue("sample")} $domain: ${result.exceptionOrNull()}"
                buildJsonObject {
                    put("domain", domain); put("membersMatched", result.isSuccess && !expectedMissing)
                    put("materialGap", expectedMissing)
                    put("failure", result.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" })
                    put("trace", result.exceptionOrNull()?.stackTrace?.take(8)?.joinToString("\n"))
                    put("hooks", JsonArray(selected.map { (id, method) -> buildJsonObject {
                        put("id", id); put("owner", method.declaringClass.name); put("name", method.name)
                        put("result", SystemSourceMethods.typeName(method.returnType))
                        put("parameters", JsonArray(method.parameterTypes.map { JsonPrimitive(SystemSourceMethods.typeName(it)) }))
                    } }))
                }.also { println("SYSTEM_BAR_SAMPLE ${row.getValue("sample")} $domain ${if (result.isSuccess) "members matched" else result.exceptionOrNull()}") }
            }
            buildJsonObject { put("sample", row.getValue("sample")); put("adapters", JsonArray(results)); put("inputSha256", digest)
                put("verification", "declarations only; no DEX query, sample code, ART, Hook or final effect executed") }
        }
        report.apply { parentFile.mkdirs(); writeText(Json { prettyPrint = true }.encodeToString(JsonArray(reports))) }
        assertEquals(rows.size, reports.size)
        assertTrue(regressions.joinToString("\n"), regressions.isEmpty())
    }
}
