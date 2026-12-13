// Build-only Android adapter. See ../source-lock.json for immutable source provenance.
plugins {
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
}
kotlin {
    jvmToolchain(21)
    android {
        namespace = "com.hewei.hukori.artwork.legacy.icons"
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        buildToolsVersion = "37.0.0"
        minSdk = 26
    }
    sourceSets {
        commonMain {
            kotlin.srcDirs("../legacy-artwork/extended", "../legacy-artwork/basic", "../legacy-artwork/identity")
            dependencies {
                implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
            }
        }
    }
}
