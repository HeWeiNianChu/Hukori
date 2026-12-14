import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension

plugins {
    id("com.android.kotlin.multiplatform.library") version "9.5.3" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}
subprojects {
    group = "top.yukonga.miuix.kmp"
    version = "0.9.5-rc06-5c732e11"
    if (project.name in setOf("legacy-icons", "legacy-glass-icons")) {
        group = "com.hewei.hukori.artwork"
        version = "bc1024d7"
    }
    // Preserve the profiles from the exact imported source, without copying or editing them.
    pluginManager.withPlugin("com.android.kotlin.multiplatform.library") {
        extensions.configure<KotlinMultiplatformAndroidComponentsExtension> {
            onVariants { variant ->
                val profiles = layout.projectDirectory.dir("../upstream/${project.name}/src/androidMain/baselineProfiles")
                if (profiles.asFile.isDirectory) {
                    variant.sources.baselineProfiles?.addStaticSourceDirectory(profiles.asFile.absolutePath)
                }
            }
        }
    }
    dependencyLocking { lockAllConfigurations() }
    configurations.configureEach {
        resolutionStrategy.dependencySubstitution {
            for (name in listOf("runtime", "runtime-android")) substitute(module("org.jetbrains.compose.runtime:$name")).using(module("androidx.compose.runtime:runtime:1.13.0"))
            for (name in listOf("runtime-saveable", "runtime-saveable-android")) substitute(module("org.jetbrains.compose.runtime:$name")).using(module("androidx.compose.runtime:runtime-saveable:1.13.0"))
        }
    }
}
