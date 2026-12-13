plugins { id("com.android.library") }
android {
    namespace = "com.hewei.hukori.ipc"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 26
        testApplicationId = "com.hewei.hukori.ipc.peercheck"
        testInstrumentationRunner = "com.hewei.hukori.ipc.PeerIpcInstrumentation"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21; isCoreLibraryDesugaringEnabled = true }
    buildFeatures { aidl = true }
    defaultConfig { consumerProguardFiles("consumer-rules.pro") }
}
dependencies {
    implementation(project(":core-store"))
    api(project(":core-model"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    testImplementation("junit:junit:4.13.2")
}

// Shared delivery verifies both Debug and Release host contracts on the pinned AGP.
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests.getValue(com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE).enable = true
    }
}
