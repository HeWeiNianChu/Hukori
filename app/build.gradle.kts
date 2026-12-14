import java.util.Properties
plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose"); id("org.jetbrains.kotlin.plugin.serialization") }
val signing = Properties().apply { rootProject.file("signing.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
val applicationSetBenchmarkReview = providers.gradleProperty("hukoriApplicationSetBenchmarkReview").orNull == "true"
val androidTestSuite = providers.gradleProperty("hukoriAndroidTestSuite").getOrElse("all")
val scopedTestSources = mapOf(
    "screen-tools" to listOf("src/screenToolsAndroidTest/java"),
    "state-condition" to listOf("src/stateConditionAndroidTest/java", "src/uiEditorTestSupport/java"),
    "gesture" to listOf("src/gestureUiAndroidTest/java", "src/uiEditorTestSupport/java"),
    "execution-domain" to listOf("src/executionDomainAndroidTest/java", "src/uiEditorTestSupport/java"),
)
val scopedTestPackages = mapOf(
    "screen-tools" to "com.hewei.hukori.screentoolshewei.editorcheck",
    "state-condition" to "com.hewei.hukori.stateui.editorcheck",
    "gesture" to "com.hewei.hukori.gestureshewei.editorcheck",
    "execution-domain" to "com.hewei.hukori.domainnav.editorcheck",
)
require(androidTestSuite == "all" || androidTestSuite in scopedTestSources) { "Unknown hukoriAndroidTestSuite: $androidTestSuite" }
val ownedBackendReview = providers.gradleProperty("hukoriOwnedBackendReview").orNull == "true" || providers.gradleProperty("hukoriCapabilityReview").orNull == "true"
android {
    // Match native producers so AGP strips their libraries with the installed NDK.
    ndkVersion = "30.0.16248370"
    sourceSets.getByName("androidTest") {
        // Share source bodies and Kotlin friend visibility without compiling other domains.
        val common = listOf("src/uiTestCommon/java")
        if (androidTestSuite != "all") {
            val selected = common + scopedTestSources.getValue(androidTestSuite)
            java.setSrcDirs(selected)
            kotlin.setSrcDirs(selected)
            manifest.srcFile("src/uiTestCommon/AndroidManifest.xml")
        } else {
            (common + scopedTestSources.values.flatten()).distinct().forEach { java.srcDir(it); kotlin.srcDir(it) }
            kotlin.srcDir(rootProject.file("tools/connectivity-benchmark/src"))
            kotlin.srcDir(rootProject.file("tools/input-benchmark/src"))
        }
    }
    namespace = "com.hewei.hukori"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { applicationId = "com.hewei.hukori"; minSdk = 26; targetSdk = 37; versionCode = 125; versionName = "0.59.3"; testInstrumentationRunner = "com.hewei.hukori.validation.HukoriInstrumentation" }
    defaultConfig.buildConfigField("boolean", "OWNED_BACKEND_REVIEW", ownedBackendReview.toString())
    if (ownedBackendReview) { defaultConfig.applicationId = "com.hewei.hukori.backendtest" }
    if (providers.gradleProperty("hukoriCapabilityReview").orNull == "true") { defaultConfig.applicationId = "com.hewei.hukori.capabilitycheck" }
    if (providers.gradleProperty("hukoriFrozenReview").orNull == "true") { defaultConfig.applicationId = "com.hewei.hukori.frozencheck" }
    if (providers.gradleProperty("hukoriEditorReview").orNull == "true") {
        val reviewId = providers.gradleProperty("hukoriEditorReviewId").getOrElse("com.hewei.hukori.editorcheck")
        require(reviewId == "com.hewei.hukori.editorcheck" || reviewId.matches(Regex("com\\.hewei\\.hukori\\.[a-z][a-z0-9]*\\.editorcheck")))
        defaultConfig.applicationId = reviewId
        if (reviewId in setOf("com.hewei.hukori.controlwait.editorcheck", "com.hewei.hukori.controlwaithewei.editorcheck")) {
            defaultConfig.testInstrumentationRunner = "com.hewei.hukori.validation.ControlWaitInstrumentation"
        }
        if (reviewId == "com.hewei.hukori.stateui.editorcheck") {
            defaultConfig.testInstrumentationRunner = "com.hewei.hukori.validation.StateConditionUiInstrumentation"
        }
        if (reviewId == "com.hewei.hukori.screentoolshewei.editorcheck") {
            defaultConfig.testInstrumentationRunner = "com.hewei.hukori.validation.ScreenToolsInstrumentation"
        }
        if (reviewId == "com.hewei.hukori.gestureshewei.editorcheck") {
            defaultConfig.testInstrumentationRunner = "com.hewei.hukori.validation.GestureUiInstrumentation"
        }
    }
    if (providers.gradleProperty("hukoriPredictiveReview").orNull == "true") { defaultConfig.applicationId = "com.hewei.hukori.predictivecheck" }
    if (androidTestSuite != "all") {
        require(defaultConfig.applicationId == scopedTestPackages.getValue(androidTestSuite) &&
            providers.gradleProperty("hukoriTestBuildType").getOrElse("debug") == "debug" &&
            providers.gradleProperty("hukoriGestureSystemReview").orNull != "true") {
            "$androidTestSuite suite requires its isolated Debug editor package"
        }
    }
    if (androidTestSuite == "execution-domain") {
        defaultConfig.testInstrumentationRunner = "com.hewei.hukori.validation.HukoriDomainUiInstrumentation"
    }
    // Explicit smoke target; androidTest's ${applicationId} may name the test APK.
    defaultConfig.manifestPlaceholders["hukoriUiTargetPackage"] = defaultConfig.applicationId!!
    defaultConfig.manifestPlaceholders["hukoriMatrixRunner"] = defaultConfig.testInstrumentationRunner!!
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21; isCoreLibraryDesugaringEnabled = true }
    testBuildType = providers.gradleProperty("hukoriTestBuildType").getOrElse("debug")
    if (providers.gradleProperty("hukoriGestureSystemReview").orNull == "true") {
        require(defaultConfig.applicationId == "com.hewei.hukori" && !ownedBackendReview && testBuildType == "release")
        defaultConfig.testInstrumentationRunner = "com.hewei.hukori.validation.GestureSystemInstrumentation"
        sourceSets.getByName("androidTest").manifest.srcFile("src/gestureSystemAndroidTest/AndroidManifest.xml")
    }
    // Keep this manager instrumentation separate from historical test APK certificates/data.
    if (providers.gradleProperty("hukoriCapabilityTextSystemReview").orNull == "true") {
        require(defaultConfig.applicationId == "com.hewei.hukori" && !ownedBackendReview &&
            testBuildType == "release" && androidTestSuite == "all" &&
            providers.gradleProperty("hukoriGestureSystemReview").orNull != "true") {
            "Capability text system checks require the unchanged formal manager and Release tests"
        }
        defaultConfig.testApplicationId = "com.hewei.hukori.capabilitytextsystem.test"
    }
    if (providers.gradleProperty("hukoriApplicationDirectoryReview").orNull == "true") {
        require(defaultConfig.applicationId == "com.hewei.hukori" && !ownedBackendReview &&
            testBuildType == "release" && androidTestSuite == "all" &&
            providers.gradleProperty("hukoriGestureSystemReview").orNull != "true" &&
            providers.gradleProperty("hukoriCapabilityTextSystemReview").orNull != "true") {
            "Application directory checks require the formal manager and a separate Release test package"
        }
        defaultConfig.testApplicationId = "com.hewei.hukori.applicationdirectory.test"
    }
    if (applicationSetBenchmarkReview) {
        require(defaultConfig.applicationId == "com.hewei.hukori.applicationsetshewei.editorcheck" &&
            testBuildType == "release" && androidTestSuite == "all" && !ownedBackendReview &&
            providers.gradleProperty("hukoriSignedReview").orNull == "true") {
            "Application-set measurements require their isolated signed Release fixture"
        }
        sourceSets.getByName("main").java.srcDir("src/applicationSetBenchmark/java")
        sourceSets.getByName("main").kotlin.srcDir("src/applicationSetBenchmark/java")
    }
    buildFeatures { compose = true; buildConfig = true }
    if (!signing.isEmpty) signingConfigs.create("release") {
        storeFile = file(signing.getProperty("storeFile")); storePassword = signing.getProperty("storePassword")
        keyAlias = signing.getProperty("keyAlias"); keyPassword = signing.getProperty("keyPassword")
    }
    buildTypes {
        debug { if (providers.gradleProperty("hukoriSignedReview").orNull == "true" && !signing.isEmpty) signingConfig = signingConfigs.getByName("release") }
        release {
            isMinifyEnabled = true; isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (applicationSetBenchmarkReview) proguardFiles("application-set-benchmark.pro")
            if (!signing.isEmpty) signingConfig = signingConfigs.getByName("release")
        }
    }
    // Avoid running lintVitalRelease redundantly during assembleRelease;
    // formal delivery explicitly executes :app:lintRelease with full checks.
    lint {
        checkReleaseBuilds = false
        checkDependencies = false
    }
    // Strip ~82 unused AppCompat/AndroidX locales from resources.arsc to speed up cold-start
    // AssetManager loading and reduce APK size while retaining Chinese and English resources.
    androidResources {
        localeFilters += setOf("zh", "zh-rCN", "zh-rTW", "zh-rHK", "en")
    }
    // OCR models are externalized to a future extension package; see docs/ocr-extension-externalization.md.
    packaging.jniLibs.useLegacyPackaging = true
    // Exclude jcodings legacy non-UTF-8 charset transcoders (~1.1 MB APK / ~2.6 MB unpacked) while
    // retaining Unicode CR_*/CaseFold tables required by Sora TextMate UTF-8 regex highlighting.
    // Raw icon JSON catalogs are compiled into indexed binary icons/*.hki tables in :dialog-ui.
    packaging.resources.excludes += setOf(
        "/META-INF/{AL2.0,LGPL2.1}",
        "META-INF/INDEX.LIST",
        "META-INF/services/javax.script.ScriptEngineFactory",
        "tables/Transcoder_*.bin",
        "icons/material.json",
        "icons/tabler.json",
    )
}
// Populate mergeReleaseStartupProfile with all wildcard-expanded S (startup) rules from
// expandReleaseArtProfileWildcards so R8 DEX Startup Layout co-locates all cold-start classes,
// generated lambdas, and Compose/Miuix/Hukori startup code in classes.dex (keeping HP post-startup
// rules and cold editors/engines quarantined in classes2.dex).
afterEvaluate {
    val expandTask = tasks.findByName("expandReleaseArtProfileWildcards")
    val startupTask = tasks.findByName("mergeReleaseStartupProfile")
    if (expandTask != null && startupTask != null) {
        startupTask.dependsOn(expandTask)
        startupTask.inputs.files(expandTask.outputs.files)
        startupTask.doLast {
            val expanded = expandTask.outputs.files.files.firstOrNull { it.isFile }
            val merged = startupTask.outputs.files.singleFile
            if (expanded != null && expanded.isFile) {
                val startupLines = LinkedHashSet<String>()
                if (merged.isFile) {
                    merged.forEachLine { line ->
                        val s = line.trim()
                        if (s.isNotEmpty() && !s.startsWith("#") && "*" !in s) startupLines.add(s)
                    }
                }
                expanded.forEachLine { line ->
                    val s = line.trim()
                    if (s.isEmpty() || s.startsWith("#") || "*" in s) return@forEachLine
                    if (s.startsWith("L")) {
                        startupLines.add(s)
                    } else {
                        val lIdx = s.indexOf('L')
                        if (lIdx > 0 && 'S' in s.substring(0, lIdx)) {
                            startupLines.add(s)
                        }
                    }
                }
                merged.writeText(startupLines.joinToString("\n", postfix = "\n"))
            }
        }
    }
}
dependencies {
    implementation(project(":core-network"))
    implementation(project(":dialog-ui"))
    implementation(project(":screenshot-ui"))
    implementation(project(":screen-tools-ui"))
    implementation(project(":screen-tools-worker"))
    implementation(project(":core-store"))
    implementation(project(":core-ui"))
    implementation(project(":core-model")); implementation(project(":core-runtime")); implementation(project(":core-ipc")); implementation(project(":hook-xposed")); implementation(project(":discovery"))
    compileOnly(libs.xposed.api)
    implementation(libs.xposed.service)
    implementation(libs.hiddenapibypass)
    implementation(libs.miuix.ui); implementation(libs.miuix.preference); implementation(libs.legacy.icons); implementation(libs.miuix.nav)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-splashscreen:1.2.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.ui)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("io.github.rosemoe:editor:0.24.7")
    implementation("io.github.rosemoe:language-textmate:0.24.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    androidTestImplementation(libs.xposed.api)
    androidTestImplementation("com.google.zxing:core:3.5.3") // Generate owned QR input and inspect the real decoder result.
}

// Robolectric 4.17 maps Android 16 file descriptors through public JDK accessors.
// Export this package only to host test workers; the application needs no JDK opening.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED")
}
