pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "VoiceRead"

include(":app")
include(":core-book-engine")
include(":core-cast-analyzer")
include(":core-audio-purify")
include(":core-tts-native")
include(":third-party-sherpa")
