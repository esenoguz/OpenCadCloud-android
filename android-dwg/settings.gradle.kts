pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
    val play = providers.gradleProperty("playProduction").orNull == "true"
    plugins {
        id("com.android.application") version (if (play) "8.9.2" else "8.10.1")
    }
}
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "OpenCadCloudACadRust"
include(":app")
