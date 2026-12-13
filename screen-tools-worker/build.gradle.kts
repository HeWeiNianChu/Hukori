plugins { id("com.android.library") }
android {
    namespace = "com.hewei.hukori.screentools.worker"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { minSdk = 26; consumerProguardFiles("consumer-rules.pro") }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21; isCoreLibraryDesugaringEnabled = true }
}
dependencies {
    implementation(project(":screen-tools-ui"))
    implementation(project(":core-ipc"))
    implementation(libs.hiddenapibypass)
    implementation("androidx.core:core:1.18.0")
    // OCR runtime (ONNX Runtime, OpenCV, PP-OCR models) is intentionally externalized;
    // see docs/ocr-extension-externalization.md before adding any OCR dependency here.
    implementation("com.google.zxing:core:3.5.3")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    testImplementation("junit:junit:4.13.2")
}
