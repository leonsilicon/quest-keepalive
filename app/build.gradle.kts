plugins {
    alias(libs.plugins.android.application)
}

// The Rust core (core/) is built with cargo-ndk into this directory and packaged as a JNI library.
val rustJniLibs = layout.buildDirectory.dir("rustJniLibs")
val coreDir = rootProject.layout.projectDirectory.dir("core")

android {
    namespace = "io.github.leonsilicon.questkeepalive"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "io.github.leonsilicon.questkeepalive"
        // Quest 3 and 3S run Horizon OS on Android 12L and later (Android 14 today).
        minSdk = 32
        targetSdk = 34
        versionCode = (findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = (findProperty("versionName") as String?) ?: "0.1.0-dev"
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        // The release workflow passes the keystore through these environment variables (repository secrets).
        val keystore = System.getenv("QK_KEYSTORE_FILE")
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("QK_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("QK_KEY_ALIAS")
                keyPassword = System.getenv("QK_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // With the release keystore present, debug builds share its signature, so a release APK installs over
            // them as an update and keeps the app's allowed adb key.
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets.getByName("main").jniLibs.directories.add(rustJniLibs.get().asFile.path)
}

val cargoBuild = tasks.register<Exec>("cargoBuild") {
    description = "Builds the Rust core for arm64-v8a with cargo-ndk."
    workingDir = coreDir.asFile
    inputs.dir(coreDir.dir("src"))
    inputs.file(coreDir.file("Cargo.toml"))
    inputs.file(coreDir.file("Cargo.lock"))
    outputs.dir(rustJniLibs)
    val ndk = androidComponents.sdkComponents.ndkDirectory
    doFirst { environment("ANDROID_NDK_HOME", ndk.get().asFile.absolutePath) }
    commandLine(
        "cargo", "ndk", "--target", "arm64-v8a", "--platform", "32",
        "--output-dir", rustJniLibs.get().asFile.absolutePath,
        "build", "--release", "--locked",
    )
}

tasks.named("preBuild") { dependsOn(cargoBuild) }
