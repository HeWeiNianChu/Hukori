buildscript {
    repositories { maven("https://maven.aliyun.com/repository/google"); maven("https://maven.aliyun.com/repository/public"); google(); mavenCentral() }
    dependencies {
        classpath("com.android.tools.build:gradle:9.5.3")
        classpath("org.jetbrains.kotlin:compose-compiler-gradle-plugin:2.5.0")
        classpath("org.jetbrains.kotlin:kotlin-serialization:2.5.0")
    }
}
// One Android ABI policy for application, library, Debug and instrumentation variants.
// Additional ABIs are explicit user-requested experiments, never implicit defaults.
val hukoriAndroidAbis = providers.gradleProperty("hukoriAndroidAbis").getOrElse("arm64-v8a").split(",").map(String::trim)
require(hukoriAndroidAbis.isNotEmpty() && hukoriAndroidAbis.distinct() == hukoriAndroidAbis &&
    hukoriAndroidAbis.all { it in setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") }) { "Invalid hukoriAndroidAbis" }
extra["hukoriAndroidAbis"] = hukoriAndroidAbis.joinToString(",")
val hukoriComposeVersion = libs.versions.compose.get()
subprojects {
    for (pluginId in listOf("com.android.test", "com.android.dynamic-feature")) {
        plugins.withId(pluginId) {
            extensions.configure<com.android.build.api.dsl.CommonExtension> {
                defaultConfig.ndk.abiFilters += hukoriAndroidAbis
            }
        }
    }
    plugins.withId("com.android.application") {
        extensions.configure<com.android.build.api.variant.ApplicationAndroidComponentsExtension> {
            finalizeDsl { android ->
                android.defaultConfig.ndk.abiFilters.clear()
                android.defaultConfig.ndk.abiFilters.addAll(hukoriAndroidAbis)
            }
        }
    }
    plugins.withId("com.android.library") {
        extensions.configure<com.android.build.api.variant.LibraryAndroidComponentsExtension> {
            finalizeDsl { android ->
                android.defaultConfig.ndk.abiFilters.clear()
                android.defaultConfig.ndk.abiFilters.addAll(hukoriAndroidAbis)
            }
        }
    }
    dependencyLocking { lockAllConfigurations() }
    configurations.configureEach {
        resolutionStrategy.dependencySubstitution {
            for (name in listOf("runtime", "runtime-android")) substitute(module("org.jetbrains.compose.runtime:$name")).using(module("androidx.compose.runtime:runtime:$hukoriComposeVersion"))
            for (name in listOf("runtime-saveable", "runtime-saveable-android")) substitute(module("org.jetbrains.compose.runtime:$name")).using(module("androidx.compose.runtime:runtime-saveable:$hukoriComposeVersion"))
        }
    }
}
