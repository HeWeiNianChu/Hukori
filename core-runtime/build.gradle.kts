plugins { id("com.android.library") }
val referenceMvel by configurations.creating
android {
    sourceSets.getByName("test").kotlin.srcDir(rootProject.file("tools/connectivity-benchmark/src"))
    namespace = "com.hewei.hukori.runtime"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    ndkVersion = "30.0.16248370"
    defaultConfig { minSdk = 26; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21; isCoreLibraryDesugaringEnabled = true }
    buildFeatures { aidl = true }
    defaultConfig { consumerProguardFiles("consumer-rules.pro") }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "4.1.2" } }
}
dependencies {
    referenceMvel("org.mvel:mvel2:2.6.0.Final")
    implementation(project(":core-network"))
    api(project(":core-model"))
    api(project(":core-files"))
    api(project(":core-sql"))
    implementation(project(":core-ipc"))
    // The jar embeds the upstream engines; AGP's classes-directory shortcut omits them.
    implementation(project(":engine-adapters")) {
        attributes { attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR)) }
    }
    implementation("com.jakewharton.android.repackaged:dalvik-dx:11.0.0_r3")
    implementation("androidx.annotation:annotation:1.11.0")
    implementation("org.tukaani:xz:1.12")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
}

// AGP 9.5.1 AndroidSourceDirectorySet does not implement PatternFilterable.
// Filter a task-owned staging directory, not the worker producer's reused output.
val androidAbis = rootProject.extra["hukoriAndroidAbis"] as String
val stagedHukoriFileWorkerAssets = layout.buildDirectory.dir("generated/hukoriFileWorkerAssets")
val stageHukoriFileWorkers by tasks.registering(Sync::class) {
    dependsOn(":core-files:buildFileWorkers")
    val selectedAbis = androidAbis.split(",")
    inputs.property("androidAbis", selectedAbis)
    from(project(":core-files").layout.buildDirectory.dir("worker-assets/${androidAbis.replace(',', '-')}")) {
        selectedAbis.forEach { include("hukori-files/$it/worker") }
    }
    into(stagedHukoriFileWorkerAssets)
    includeEmptyDirs = false
}
android.sourceSets.getByName("main").assets.srcDir(stagedHukoriFileWorkerAssets.get().asFile)
tasks.named("preBuild") { dependsOn(stageHukoriFileWorkers) }

tasks.withType<Test>().configureEach {
    inputs.property("hukoriBroadcastBenchmark", System.getenv("HUKORI_BROADCAST_BENCHMARK") == "true")
    // The isolated MVEL oracle compares error details too. HotSpot may otherwise
    // reuse message-less ClassCastException instances at different hot sites.
    // Timed benchmark forks keep the same default VM flags as the old baseline.
    if (System.getenv("HUKORI_DOMAIN_BENCHMARK") != "1") jvmArgs("-XX:-OmitStackTraceInFastThrow")
    inputs.files(referenceMvel)
    doFirst { systemProperty("hukori.mvel.reference", referenceMvel.singleFile.absolutePath) }
    System.getProperty("hukori.sensor.sample")?.let { systemProperty("hukori.sensor.sample", it) }
    dependsOn(":core-files:buildHostFileWorker")
    systemProperty("hukori.files.worker",project(":core-files").layout.buildDirectory.file("host/file-worker").get().asFile.absolutePath)
}

// Shared delivery requires both variants for wait snapshots and physical retirement.
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests.getValue(com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE).enable = true
    }
}
