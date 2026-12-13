import java.security.MessageDigest
import groovy.json.JsonSlurper
plugins { id("com.android.library") }
val androidAbis = (rootProject.extra["hukoriAndroidAbis"] as String).split(",")
providers.gradleProperty("hukoriSqlAbis").orNull?.let {
    val selectedAbis = it.split(",").map(String::trim)
    require(selectedAbis.toSet() == androidAbis.toSet() && selectedAbis.size == androidAbis.size) {
        "Use the shared hukoriAndroidAbis policy; SQL ABI selection must match without duplicates"
    }
}
val sqlProvider = providers.gradleProperty("hukoriSqlProvider").orElse("official").get()
check(sqlProvider in listOf("official", "ltc", "openssl")) { "Unknown SQLCipher provider" }
val providerBuildRoot = providers.gradleProperty("hukoriSqlBuildRoot").orElse(rootProject.layout.buildDirectory.dir("sqlcipher").get().asFile.absolutePath).get()
val cipherOutput = layout.buildDirectory.dir("cipher/$sqlProvider")
val cipherNative by configurations.creating { isTransitive = false }
val prepareCipher by tasks.registering {
    if (sqlProvider == "official") inputs.files(cipherNative)
    inputs.property("provider", sqlProvider)
    inputs.property("abis", androidAbis)
    inputs.file(rootProject.file("scripts/build_sqlcipher.py"))
    if (sqlProvider != "official") {
        inputs.dir(file("$providerBuildRoot/$sqlProvider/jni"))
        inputs.file(file("$providerBuildRoot/$sqlProvider/build.json"))
    }
    outputs.dir(cipherOutput)
    doLast {
        if (sqlProvider != "official") {
            val manifest = file("$providerBuildRoot/$sqlProvider/build.json")
            check(manifest.isFile) { "Build $sqlProvider first: python3 scripts/build_sqlcipher.py --provider $sqlProvider --work $providerBuildRoot" }
            val info = JsonSlurper().parse(manifest) as Map<*, *>
            check(info["provider"] == sqlProvider && info["sqlcipher"] == "4.20.0" && info["api"] == 26) { "SQLCipher build metadata mismatch" }
            val libraries = info["libraries"] as Map<*, *>
            val requiredAbis = androidAbis
            check(libraries.keys.containsAll(requiredAbis)) { "SQLCipher build is missing requested ABIs: $requiredAbis" }
            for (abi in requiredAbis) {
                val hash = libraries[abi]
                val library = file("$providerBuildRoot/$sqlProvider/jni/$abi/libsqlcipher.so")
                val actual = MessageDigest.getInstance("SHA-256").digest(library.readBytes()).joinToString("") { "%02x".format(it) }
                check(actual == hash) { "SQLCipher $abi checksum mismatch" }
            }
            sync { from(file("$providerBuildRoot/$sqlProvider/jni")); include(androidAbis.map { "$it/**" }); into(cipherOutput.get().dir("jni")) }
            return@doLast
        }
        val aar = cipherNative.singleFile
        val digest = MessageDigest.getInstance("SHA-256").digest(aar.readBytes()).joinToString("") { "%02x".format(it) }
        check(digest == "1e57857adfd29e2f5ddb4686e1e5ec6659920220d4bf182fdb5ef085b5577100") { "SQLCipher 4.20.0 artifact checksum mismatch" }
        sync { from(zipTree(aar)); include(androidAbis.map { "jni/$it/**" }); into(cipherOutput) }
    }
}
val prepareSqlNotices by tasks.registering(Sync::class) {
    from(rootProject.file("third-party/sqlcipher"))
    if (sqlProvider != "official") {
        from(file("$providerBuildRoot/$sqlProvider/notices")) { into("backend") }
        from(file("$providerBuildRoot/$sqlProvider/build.json")) { into("backend") }
        dependsOn(prepareCipher)
    }
    into(layout.buildDirectory.dir("generated/sqlNotices/sqlcipher"))
}
android {
    namespace = "com.hewei.hukori.sql"
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/sqlNotices").get().asFile)
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    ndkVersion = "30.0.16248370"
    defaultConfig {
        minSdk = 26
        ndk { abiFilters += androidAbis }
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild { cmake { arguments += "-DCIPHER_DIR=${cipherOutput.get().dir("jni").asFile}" } }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "4.1.2" } }
    // Imported SQLCipher is packaged by the external-native-build model.
}
tasks.named("preBuild") { dependsOn(prepareSqlNotices) }
tasks.configureEach { if(name.startsWith("configureCMake") || name.startsWith("buildCMake") || name == "preBuild") dependsOn(prepareCipher) }
dependencies {
    val localCipher = providers.gradleProperty("hukoriSqlCipherAar").orNull
    if (localCipher != null) add(cipherNative.name, files(localCipher))
    else add(cipherNative.name, "net.zetetic:sqlcipher-android:4.20.0@aar")
    api(project(":core-ipc"))
    testImplementation("junit:junit:4.13.2")
}
