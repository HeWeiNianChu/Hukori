import java.util.Properties
import java.security.KeyStore
import java.security.MessageDigest
plugins { id("com.android.library") }
val credentials=Properties().apply { rootProject.file("signing.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
val managerCert=if(credentials.isEmpty) "ed0719cc5bd60a1ef279f3c2dfdae98d09b731110936a259681d2148a724dc1e" else {
    val store=KeyStore.getInstance(KeyStore.getDefaultType())
    rootProject.file(credentials.getProperty("storeFile")).inputStream().use { store.load(it,credentials.getProperty("storePassword").toCharArray()) }
    MessageDigest.getInstance("SHA-256").digest(store.getCertificate(credentials.getProperty("keyAlias")).encoded).joinToString("") { "%02x".format(it) }
}
android {
    namespace = "com.hewei.hukori.hook.xposed"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { minSdk = 26; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21; isCoreLibraryDesugaringEnabled = true }
    buildFeatures { aidl = true; buildConfig = true }
    defaultConfig { buildConfigField("String","MANAGER_CERT","\"$managerCert\"") }
    defaultConfig { consumerProguardFiles("consumer-rules.pro") }
}
dependencies {
    implementation(project(":core-network"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation(project(":dialog-ui"))
    implementation(project(":screenshot-ui"))
    implementation(project(":screen-tools-ui"))
    implementation(project(":core-store"))
    implementation(project(":core-runtime"))
    implementation(project(":core-ipc"))
    implementation(project(":discovery"))
    compileOnly(libs.xposed.api)
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.ow2.asm:asm:9.9")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation(libs.xposed.api)
}

// Shared delivery verifies both Debug and Release host contracts on the pinned AGP.
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests.getValue(com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE).enable = true
    }
}

// Robolectric 4.17 maps Android 16 file descriptors through public JDK accessors.
// Export this package only to host test workers; the application needs no JDK opening.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED")
}
