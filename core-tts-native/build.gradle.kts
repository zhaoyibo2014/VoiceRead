import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.voiceread.tts"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 29
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DCMAKE_C_FLAGS_RELWITHDEBINFO=-O3 -DNDEBUG",
                    "-DCMAKE_CXX_FLAGS_RELWITHDEBINFO=-O3 -DNDEBUG",
                    "-DGGML_NATIVE=OFF",
                    "-DGGML_OPENMP=OFF",
                    "-DGGML_LLAMAFILE=ON",
                    "-DGGML_CPU_KLEIDIAI=ON",
                    "-DGGML_CPU_REPACK=ON",
                    "-DGGML_VULKAN=OFF",
                    "-DBUILD_SHARED_LIBS=OFF"
                )
                cppFlags += listOf("-std=c++17", "-O3", "-march=armv8.2-a+dotprod+fp16+i8mm")
                cFlags += listOf("-O3", "-march=armv8.2-a+dotprod+fp16+i8mm")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        aidl = true
    }
}

dependencies {
    implementation(project(":core-book-engine"))
    implementation(project(":third-party-sherpa"))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
}

// The four immutable weights are build inputs. Keep them out of git and ship them
// inside the APK so a first launch never needs a network connection.
val miliAssets = layout.buildDirectory.dir("generated/miliAssets")
val prepareMili by tasks.registering {
    val manifest = file("mili/models.sha256")
    inputs.file(manifest)
    outputs.dir(miliAssets)
    val offline = gradle.startParameter.isOffline
    doLast {
        val root = miliAssets.get().dir("mili").asFile.apply { mkdirs() }
        fun File.digest() = MessageDigest.getInstance("SHA-256").digest(readBytes())
            .joinToString("") { "%02x".format(it) }
        manifest.readLines().forEach { line ->
            val (sha, name) = line.split("  ")
            val target = root.resolve(name)
            if (target.isFile && target.digest() == sha) return@forEach
            check(!offline) { "Missing Mili asset $name. Run :core-tts-native:prepareMili online first." }
            val dir = if ("-yomi-" in name) "mili-yomi-zh" else "mili-tts-zh"
            val url = URI("https://huggingface.co/kevinzhow/mili-tts/resolve/v0.2.0/$dir/$name").toURL()
            val tmp = File.createTempFile("mili", ".part", root.parentFile)
            try {
                url.openConnection().apply { connectTimeout = 30000; readTimeout = 90000 }
                    .getInputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                check(tmp.digest() == sha) { "SHA-256 mismatch for $name" }
                tmp.copyTo(target, overwrite = true)
            } finally {
                tmp.delete()
            }
        }
        manifest.copyTo(root.resolve("models.sha256"), overwrite = true)
    }
}
android.sourceSets["main"].assets.srcDir(miliAssets)
tasks.named("preBuild") { dependsOn(prepareMili) }
