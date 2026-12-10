pluginManagement {
    repositories { gradlePluginPortal(); mavenCentral() }
    plugins { kotlin("jvm") version "2.0.21" }
}
dependencyResolutionManagement {
    repositories { mavenCentral() }
}
rootProject.name = "VoiceRead"
include(":core-book-engine", ":core-cast-analyzer")
project(":core-book-engine").projectDir = file("../core-book-engine")
project(":core-cast-analyzer").projectDir = file("../core-cast-analyzer")
