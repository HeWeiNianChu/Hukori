plugins { `java-library` }

// Compile the small, reviewable source overlay against the exact upstream binaries.
// The published jar contains each upstream class exactly once, with these overrides.
val upstream by configurations.creating
dependencies {
    upstream("org.mvel:mvel2:2.6.0.Final")
    upstream("org.mozilla:rhino:1.9.2")
    compileOnly("org.mvel:mvel2:2.6.0.Final")
    compileOnly("org.mozilla:rhino:1.9.2")
}
java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }
tasks.jar {
    dependsOn(tasks.classes)
    duplicatesStrategy = DuplicatesStrategy.FAIL
    from({ upstream.map { zipTree(it) } }) {
        exclude("META-INF/**", "module-info.class")
        exclude { entry ->
            entry.path.endsWith(".class") && sourceSets.main.get().output.classesDirs.any {
                it.resolve(entry.path).isFile
            }
        }
    }
    from(listOf("LICENSE-MVEL", "LICENSE-RHINO", "NOTICE.md")) { into("META-INF/hukori") }
}
