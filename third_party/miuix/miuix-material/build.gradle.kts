// Build-only Android adapter. See ../source-lock.json for immutable source provenance.
plugins {
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
}
kotlin {
    jvmToolchain(21)
    android {
        namespace = "top.yukonga.miuix.kmp.material"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        buildToolsVersion = "37.0.0"
        minSdk = 26
    }
    sourceSets {
        commonMain {
            kotlin.srcDir("../upstream/miuix-material/src/commonMain/kotlin")
            dependencies {
                api("org.jetbrains.androidx.lifecycle:lifecycle-runtime:2.11.0")
                implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
            }
        }
        androidMain { kotlin.srcDir("../upstream/miuix-material/src/androidMain/kotlin") }
    }
}
