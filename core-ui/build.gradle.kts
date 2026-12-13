plugins { id("com.android.library"); id("org.jetbrains.kotlin.plugin.compose") }
android {
 namespace = "com.hewei.hukori.ui.design"; compileSdk { version = release(37) { minorApiLevel = 2 } }
 defaultConfig { minSdk = 26 }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
 buildFeatures { compose = true }
}
dependencies {
 api(project(":core-model"))
 api(libs.androidx.compose.ui); api(libs.androidx.compose.foundation)
 implementation("androidx.activity:activity-ktx:1.13.0")
 implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
 api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
 api(libs.kotlinx.collections.immutable)
 api(libs.miuix.ui); api(libs.miuix.preference); api(libs.legacy.icons); api(libs.miuix.nav)
 api(libs.miuix.blur); api(libs.miuix.material); api(libs.miuix.glass); api(libs.miuix.icons.symbol); api(libs.legacy.glass.icons)
 testImplementation("junit:junit:4.13.2")
}
