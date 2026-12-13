plugins { id("com.android.library") }
android {
    namespace = "com.hewei.hukori.screenshot"; compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { minSdk = 26; consumerProguardFiles("consumer-rules.pro") }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
    buildFeatures { viewBinding = true }
}
dependencies {
    api(project(":core-model"))
    implementation(libs.hiddenapibypass)
    implementation(project(":core-ipc"))
    implementation("androidx.appcompat:appcompat:1.7.1")
    api("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("com.google.android.material:material:1.13.0")
    testImplementation("junit:junit:4.13.2")
}
