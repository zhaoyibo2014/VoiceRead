plugins {
    kotlin("jvm")
    application
}
version = "1.0.3"
kotlin {
    jvmToolchain(17)
    sourceSets.main {
        kotlin.srcDir("../core-tts-native/src/main/kotlin")
        kotlin.include("com/voiceread/desktop/**", "**/g2p/**", "**/CustomVitsWithBertEngine.kt", "**/AudioDspPostProcessor.kt")
    }
}
dependencies {
    implementation(project(":core-book-engine"))
    implementation(project(":core-cast-analyzer"))
    implementation("com.microsoft.onnxruntime:onnxruntime:1.20.0")
    implementation("net.java.dev.jna:jna:5.16.0")
    testImplementation("junit:junit:4.13.2")
}
application { mainClass.set("com.voiceread.desktop.ReaderKt") }
tasks.jar {
    manifest.attributes("Main-Class" to application.mainClass.get(),
        "Class-Path" to configurations.runtimeClasspath.get().files.joinToString(" ") { it.name })
}

// Reuse the app name, shared engine messages and common labels without the Android SDK.
tasks.processResources {
    from("../app/src/main/res") {
        include("values*/strings.xml")
        into("shared")
    }
}

tasks.processResources {
    from("../core-tts-native/mili/models.sha256") { into("mili") }
    from("../core-tts-native/src/main/assets/licenses/mili") { into("licenses/mili") }
}
