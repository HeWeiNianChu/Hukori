pluginManagement {
    repositories { maven("https://maven.aliyun.com/repository/google"); maven("https://maven.aliyun.com/repository/public"); google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository { maven("https://repo.maven.apache.org/maven2") }
            filter {
                includeGroup("net.zetetic"); includeGroup("org.tukaani"); includeGroup("com.squareup.okhttp3"); includeGroup("com.squareup.okio"); includeModule("io.github.biezhi", "TinyPinyin"); includeModule("org.ahocorasick", "ahocorasick")
            }
        }
        exclusiveContent {
            // Official Maven Central endpoint for the pinned screen-tool libraries.
            // ONNX Runtime and OpenCV were intentionally removed from the main APK;
            // see docs/ocr-extension-externalization.md.
            forRepository { maven("https://repo1.maven.org/maven2") }
            filter {
                includeGroup("com.google.zxing")
            }
        }
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
    }
}
rootProject.name = "Hukori"
include(":engine-adapters")
include(":app", ":core-model", ":core-runtime", ":core-ipc", ":hook-xposed", ":discovery", ":test-target")

include(":core-ui")

include(":core-store")


include(":dialog-ui")

include(":core-sql")

include(":core-files")

include(":screenshot-ui")


include(":screen-tools-ui")
include(":screen-tools-worker")
// Every Miuix runtime module resolves to the same reviewed source commit.
includeBuild("third_party/miuix") {
    dependencySubstitution {
        for (name in listOf("legacy-icons", "legacy-glass-icons")) {
            substitute(module("com.hewei.hukori.artwork:$name")).using(project(":$name"))
        }
        for (name in listOf("core", "ui", "preference", "material", "blur", "glass", "icons-symbol", "squircle", "nav")) {
            substitute(module("top.yukonga.miuix.kmp:miuix-$name")).using(project(":miuix-$name"))
            substitute(module("top.yukonga.miuix.kmp:miuix-$name-android")).using(project(":miuix-$name"))
        }
    }
}

include(":core-network")
