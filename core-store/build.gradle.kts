plugins { id("com.android.library") }
android {
    namespace = "com.hewei.hukori.store"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { minSdk = 26; consumerProguardFiles("consumer-rules.pro") }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21; isCoreLibraryDesugaringEnabled = true }
    sourceSets["main"].jniLibs.setSrcDirs(listOf(layout.buildDirectory.dir("native/jni")))
}
dependencies {
    api(project(":core-model"))
    api("com.google.protobuf:protobuf-javalite:3.25.5")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    testImplementation("junit:junit:4.13.2")
}

apply(from = rootProject.file("gradle/hukori-native.gradle.kts"))
tasks.named("preBuild").configure { dependsOn("buildStoreNative") }

// Shared delivery verifies both Debug and Release host contracts on the pinned AGP.
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests.getValue(com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE).enable = true
    }
}
