plugins { id("com.android.library"); id("org.jetbrains.kotlin.plugin.serialization") }
android {
    namespace = "com.hewei.hukori.network"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    testOptions { unitTests.isReturnDefaultValues = true } // Coordinator tests use inert Binder stubs; no device is simulated.
    defaultConfig { minSdk = 26; consumerProguardFiles("consumer-rules.pro") }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21; isCoreLibraryDesugaringEnabled = true }
}
dependencies {
    api(project(":core-model"))
    implementation(project(":core-ipc"))
    implementation(project(":core-store"))
    api("com.squareup.okhttp3:okhttp:5.5.1")
    api("com.squareup.okio:okio:3.18.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.5.1")
}
