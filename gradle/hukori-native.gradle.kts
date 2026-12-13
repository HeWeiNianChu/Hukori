import groovy.json.JsonSlurper

// Applied only to native-producing modules. No Project access in task actions.
val nativeKind = if (project.name == "core-store") "lmdb" else "file-worker"
val nativeName = if (nativeKind == "lmdb") "buildStoreNative" else "buildFileWorkers"
val nativeAbis = (rootProject.extra["hukoriAndroidAbis"] as String).split(",")
val nativeMetadata = providers.exec {
    commandLine("python3", rootProject.file("scripts/hukori_native_inputs.py"), "--kind", nativeKind)
}.standardOutput.asText
@Suppress("UNCHECKED_CAST")
val nativeInputs = JsonSlurper().parseText(nativeMetadata.get()) as Map<String, Any>
val nativeRoot = rootProject.layout.projectDirectory
val nativeTask = tasks.register<HukoriNativeTask>(nativeName) {
    kind.set(nativeKind)
    abis.set(nativeAbis)
    api.set(26)
    workspace.set(nativeRoot)
    python.set(nativeInputs["python"] as String)
    ndk.set(nativeInputs["ndk"] as String)
    cargo.set(nativeInputs["cargo"] as String)
    rustc.set(nativeInputs["rustc"] as String)
    @Suppress("UNCHECKED_CAST")
    nativeEnvironment.set(nativeInputs["environment"] as Map<String, String>)
    @Suppress("UNCHECKED_CAST")
    toolIdentity.set(nativeInputs["identity"] as Map<String, String>)
    @Suppress("UNCHECKED_CAST")
    val toolPaths = nativeInputs["tool_inputs"] as List<String>
    toolPaths.forEach { path ->
        val input = file(path)
        toolInputs.from(if (input.isDirectory) fileTree(input) else files(input))
    }
    sourceInputs.from(nativeRoot.file("scripts/build_native.py"), nativeRoot.file("scripts/hukori_native_inputs.py"),
        nativeRoot.file("scripts/hukori_build.py"), nativeRoot.file("scripts/build_file_worker.py"),
        nativeRoot.file("scripts/build_store_native.sh"), nativeRoot.file("gradle/hukori-native.gradle.kts"))
    if (nativeKind == "lmdb") {
        sourceInputs.from(rootProject.fileTree("native/lmdb") { exclude("target/**") })
        outputDirectory.set(layout.buildDirectory.dir("native/jni"))
    } else {
        sourceInputs.from(fileTree("src/main/cpp"))
        outputDirectory.set(layout.buildDirectory.dir("worker-assets/${nativeAbis.joinToString("-")}"))
    }
    cargoDirectory.set(layout.buildDirectory.dir("native/cargo"))
    // Off until this task's paired benchmark passes; this property changes cache
    // use only, not the build inputs/command or what constitutes correctness.
    cacheEnabled.set(providers.gradleProperty("hukoriNativeCache").map { it == "true" }.orElse(false))
    cacheSafe.set(nativeInputs["cache_safe"] as Boolean)
    if (!(nativeInputs["cache_safe"] as Boolean)) {
        logger.lifecycle("Hukori native cache disabled: unmodelled custom Cargo/flags; original compilation remains available")
    }
}
