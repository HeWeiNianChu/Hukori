// Build-only Android adapter. See ../source-lock.json for immutable source provenance.
plugins {
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
}
apply(from = "../squircle-sdf.gradle.kts")

kotlin {
    jvmToolchain(21)
    android {
        namespace = "top.yukonga.miuix.kmp.squircle"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        buildToolsVersion = "37.0.0"
        minSdk = 26
    }
    sourceSets {
        commonMain {
            kotlin.srcDir("../upstream/miuix-squircle/src/commonMain/kotlin")
            kotlin.srcDir(tasks.named("bakeSquircleSdf"))
            dependencies {
                api(project(":miuix-material"))
                implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
            }
        }
        androidMain { kotlin.srcDir("../upstream/miuix-squircle/src/androidMain/kotlin") }
    }
}
