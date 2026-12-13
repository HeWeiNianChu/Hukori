// Build-only Android adapter. See ../source-lock.json for immutable source provenance.
plugins {
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
}
kotlin {
    jvmToolchain(21)
    android {
        namespace = "top.yukonga.miuix.kmp.ui"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        buildToolsVersion = "37.0.0"
        minSdk = 26
    }
    sourceSets {
        commonMain {
            kotlin.srcDir("../upstream/miuix-ui/src/commonMain/kotlin")
            dependencies {
                implementation(project(":miuix-icons-symbol"))
                api(project(":miuix-core"))
                api(project(":miuix-squircle"))
                api("org.jetbrains.compose.foundation:foundation:1.13.0")
                implementation("androidx.navigationevent:navigationevent-compose:1.2.0")
                implementation("org.jetbrains.compose.material3:material3-window-size-class:1.13.0")
                implementation("com.materialkolor:material-color-utilities:6.1.0")
            }
        }
        androidMain { kotlin.srcDir("../upstream/miuix-ui/src/androidMain/kotlin") }
    }
}
