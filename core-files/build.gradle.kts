plugins { `java-library` }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }
apply(from = rootProject.file("gradle/hukori-native.gradle.kts"))
dependencies { testImplementation("junit:junit:4.13.2") }

val hostWorker = tasks.register<Exec>("buildHostFileWorker") {
    inputs.files("src/main/cpp/file_worker.cpp", "src/main/cpp/file_watch.h")
    val binary=layout.buildDirectory.file("host/file-worker")
    outputs.file(binary)
    doFirst { binary.get().asFile.parentFile.mkdirs() }
    commandLine("c++", "-std=c++17", "-D_FILE_OFFSET_BITS=64", "-O2", "-Wall", "-Wextra", "-Werror", "-pthread", file("src/main/cpp/file_worker.cpp"), "-o", binary.get().asFile)
}
tasks.withType<Test>().configureEach {
    dependsOn(hostWorker)
    systemProperty("hukori.files.worker",layout.buildDirectory.file("host/file-worker").get().asFile.absolutePath)
}
