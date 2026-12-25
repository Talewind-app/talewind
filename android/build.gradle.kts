plugins {
    id("com.android.application") version "8.9.1" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0" apply false
}

// Signs release builds of all three apps with one key, which stays out of the repository.
// `talewindSigning` names a file with storeFile, storePassword, keyAlias and keyPassword; see CONTRIBUTING.md.
// Without it, release builds come out unsigned.
val signing = providers.gradleProperty("talewindSigning").orElse(providers.environmentVariable("TALEWIND_SIGNING")).orNull
    ?.let { path -> java.util.Properties().apply { file(path).inputStream().use(::load) } }
subprojects {
    plugins.withId("com.android.application") {
        extensions.configure<com.android.build.api.dsl.ApplicationExtension>("android") {
            if (signing != null) buildTypes.getByName("release").signingConfig = signingConfigs.create("play") {
                storeFile = file(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }
}
