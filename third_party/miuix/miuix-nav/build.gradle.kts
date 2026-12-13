// Build-only Android adapter. See ../source-lock.json for immutable source provenance.
plugins {
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
}
kotlin {
    jvmToolchain(21)
    android {
        namespace = "top.yukonga.miuix.kmp.nav"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        buildToolsVersion = "37.0.0"
        minSdk = 26
    }
    sourceSets {
        commonMain {
            kotlin.srcDir("../upstream/miuix-nav/src/commonMain/kotlin")
            dependencies {
                implementation(project(":miuix-squircle"))
                implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
                implementation("androidx.navigationevent:navigationevent-compose:1.2.0")
                implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime:2.11.0")
                implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
                implementation("org.jetbrains.androidx.lifecycle:lifecycle-viewmodel:2.11.0")
                implementation("org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
                implementation("org.jetbrains.kotlinx:kotlinx-collections-immutable:0.5.2")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            }
        }
        androidMain { kotlin.srcDir("../upstream/miuix-nav/src/androidMain/kotlin") }
    }
}
