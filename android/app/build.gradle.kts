plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Tells test builds apart, which all have the same version, in bug reports.
val commit = runCatching {
    providers.exec {
        commandLine("git", "rev-parse", "--short", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
}.getOrDefault("").ifEmpty { "unknown" }

android {
    namespace = "app.talewind"
    compileSdk = 36
    ndkVersion = "27.2.12479018"
    defaultConfig {
        applicationId = "app.talewind"
        minSdk = 26
        targetSdk = 36
        versionCode = providers.gradleProperty("talewindVersionCode").get().toInt()
        versionName = providers.gradleProperty("talewindVersionName").get()
        // The Rust core is only built for these. Without this, 32-bit phones could install Talewind but not open it.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        buildConfigField("String", "DROPBOX_APP_KEY", "\"${providers.gradleProperty("dropboxAppKey").getOrElse("")}\"")
        buildConfigField("String", "ONEDRIVE_CLIENT_ID", "\"${providers.gradleProperty("onedriveClientId").getOrElse("")}\"")
        buildConfigField("String", "REPORT_REPO", "\"${providers.gradleProperty("reportRepo").getOrElse("")}\"")
        buildConfigField("String", "FEEDBACK_SERVICE", "\"${providers.gradleProperty("feedbackService").getOrElse("")}\"")
        buildConfigField("String", "COMMIT", "\"$commit\"")
    }
    // Puts the function names of the Rust core in the bundle, so Play Console can show where it crashed.
    buildTypes.getByName("release") { ndk { debugSymbolLevel = "SYMBOL_TABLE" } }
    signingConfigs {
        // Shared throwaway key, so any debug build can update another in place. Never use it for a release.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    sourceSets["main"].java.srcDir(layout.buildDirectory.dir("generated/uniffi"))
    sourceSets["main"].java.srcDir("../shared/src")
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("rustJniLibs"))
}

// Builds the Rust core for Android ABIs (needs cargo-ndk + Android NDK) and generates Kotlin bindings.
val rustRoot = rootProject.projectDir.parentFile
val buildRust by tasks.registering(Exec::class) {
    workingDir = rustRoot
    commandLine("cargo", "ndk", "-t", "arm64-v8a", "-t", "x86_64",
        "-o", layout.buildDirectory.dir("rustJniLibs").get().asFile.path,
        "build", "--release", "-p", "talewind-core")
}
val genBindings by tasks.registering(Exec::class) {
    dependsOn(buildRust)
    workingDir = rustRoot
    commandLine("cargo", "run", "-q", "--bin", "uniffi-bindgen", "--", "generate",
        "--library", "target/x86_64-linux-android/release/libtalewind_core.so",
        "--language", "kotlin", "--out-dir", layout.buildDirectory.dir("generated/uniffi").get().asFile.path)
}
tasks.named("preBuild") { dependsOn(genBindings) }

dependencies {
    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-session:$media3")
    implementation("androidx.media3:media3-datasource:$media3")
    implementation("androidx.media3:media3-transformer:$media3")
    implementation("androidx.work:work-runtime:2.10.0")
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("sh.calvin.reorderable:reorderable:2.4.3")
    implementation("io.coil-kt.coil3:coil-compose:3.1.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.1.0")
    implementation("com.google.android.gms:play-services-wearable:19.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.9.0")
}
