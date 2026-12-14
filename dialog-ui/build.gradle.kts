import groovy.json.JsonSlurper
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

plugins { id("com.android.library"); id("org.jetbrains.kotlin.plugin.compose") }

@CacheableTask
abstract class GenerateIconIndexTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val outIcons = outputDir.get().asFile.resolve("icons").apply { mkdirs() }
        val slurper = JsonSlurper()
        for (source in inputFiles.files) {
            if (!source.name.endsWith(".json")) continue
            val family = source.name.removeSuffix(".json")
            @Suppress("UNCHECKED_CAST")
            val raw = slurper.parse(source) as Map<String, List<String>>
            val sorted = raw.entries.map { (name, paths) ->
                name.toByteArray(Charsets.UTF_8) to paths.map { it.toByteArray(Charsets.UTF_8) }
            }.sortedWith { a, b -> compareUnsignedBytes(a.first, b.first) }

            val payload = ByteArrayOutputStream(source.length().toInt())
            val payloadOut = DataOutputStream(payload)
            val offsets = IntArray(sorted.size + 1)
            for (i in sorted.indices) {
                offsets[i] = payloadOut.size()
                val (nameBytes, pathList) = sorted[i]
                require(nameBytes.size <= 0xFFFF) { "Icon name too long in $family" }
                require(pathList.size <= 0xFFFF) { "Too many paths in $family" }
                payloadOut.writeShort(nameBytes.size)
                payloadOut.write(nameBytes)
                payloadOut.writeShort(pathList.size)
                for (pathBytes in pathList) {
                    require(pathBytes.size <= 0xFFFF) { "Icon path too long in $family" }
                    payloadOut.writeShort(pathBytes.size)
                    payloadOut.write(pathBytes)
                }
            }
            offsets[sorted.size] = payloadOut.size()
            payloadOut.flush()

            val target = outIcons.resolve("$family.hki")
            DataOutputStream(BufferedOutputStream(target.outputStream())).use { out ->
                out.writeByte('H'.code); out.writeByte('K'.code); out.writeByte('I'.code); out.writeByte('1'.code)
                out.writeInt(sorted.size)
                for (offset in offsets) out.writeInt(offset)
                payload.writeTo(out)
            }
        }
    }

    private fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }
}

val generateIconIndex = tasks.register<GenerateIconIndexTask>("generateIconIndex") {
    inputFiles.from(
        layout.projectDirectory.file("src/main/resources/icons/material.json"),
        layout.projectDirectory.file("src/main/resources/icons/tabler.json"),
    )
    outputDir.set(layout.buildDirectory.dir("generated/iconIndex"))
}

android {
    namespace = "com.hewei.hukori.dialog"; compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
    buildFeatures { compose = true }
    defaultConfig { consumerProguardFiles("consumer-rules.pro") }
    packaging { resources { excludes += setOf("icons/material.json", "icons/tabler.json") } }
}
androidComponents {
    onVariants { variant ->
        variant.sources.resources?.addGeneratedSourceDirectory(
            generateIconIndex,
            GenerateIconIndexTask::outputDir,
        )
    }
}
dependencies {
    implementation(project(":core-ui"))
    implementation(project(":core-ipc")); implementation(project(":core-runtime"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
}
