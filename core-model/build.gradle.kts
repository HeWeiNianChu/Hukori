plugins { id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization") }
android {
    namespace = "com.hewei.hukori.model"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { minSdk = 26; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21; isCoreLibraryDesugaringEnabled = true }
    buildFeatures { aidl = true }
    defaultConfig { consumerProguardFiles("consumer-rules.pro") }
}
dependencies {
    implementation("com.google.re2j:re2j:1.8")
    implementation("io.github.biezhi:TinyPinyin:2.0.3.RELEASE")
    api(libs.serialization)
    implementation("com.google.protobuf:protobuf-javalite:3.25.5")
    api("org.jetbrains.kotlinx:kotlinx-collections-immutable:0.5.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    testImplementation("junit:junit:4.13.2")
}
