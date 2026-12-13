// Hukori Android build adapter; upstream sources remain byte-for-byte intact.
pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google(); mavenCentral(); gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google(); mavenCentral()
    }
}
rootProject.name = "hukori-miuix-source"
include(":miuix-core")
include(":miuix-ui")
include(":miuix-preference")
include(":miuix-material")
include(":miuix-blur")
include(":miuix-glass")
include(":legacy-glass-icons")
include(":miuix-squircle")
include(":miuix-icons-symbol")
include(":legacy-icons")
include(":miuix-nav")
