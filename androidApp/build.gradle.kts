plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

// Tag-driven releases: -PversionName=1.2.3 -PversionCode=1002003
// or env VERSION_NAME / VERSION_CODE. Local defaults mirror the upcoming release.
fun appVersionProp(name: String, envKey: String, default: String): String =
    (findProperty(name) as String?)?.takeIf { it.isNotBlank() }
        ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: default

val appVersionName: String = appVersionProp("versionName", "VERSION_NAME", "1.3.2")
val appVersionCode: Int = appVersionProp("versionCode", "VERSION_CODE", "1003002").toInt()

android {
    namespace = "com.bettermifitness.sync"
    // Pin build-tools so upstream and F-Droid builds use the same
    // aapt2/apksigner and produce identical APK contents.
    buildToolsVersion = "37.0.0"
    // API 37 platforms are published with minor versions (android-37.2);
    // minorApiLevel points AGP at platforms/android-37.2.
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.bandspin.sync"
        minSdk = 31
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // Release builds use the private release key when its environment
    // variables are set (GitHub release CI). Without them, for example
    // F-Droid and local builds, the release APK is left unsigned so the
    // builder can sign it with its own key.
    val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
    val bundledBandSpinKeystore = file("bandspin-release.jks")
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (!releaseKeystorePath.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        } else if (bundledBandSpinKeystore.exists()) {
            create("release") {
                storeFile = bundledBandSpinKeystore
                storePassword = "bandspin2027"
                keyAlias = "bandspin"
                keyPassword = "bandspin2027"
            }
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (!releaseKeystorePath.isNullOrBlank() || bundledBandSpinKeystore.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // Reproducible builds (F-Droid): the encrypted dependency list in
    // the APK signing block differs between builders, so do not embed it.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    // Keep all moko locales in the APK/AAB (system language can switch without redownload).
    bundle {
        language {
            enableSplit = false
        }
    }
}

// Reproducible builds (F-Droid): baseline.prof generation is not
// deterministic across machines with different CPU core counts, so
// skip the ART profile tasks and ship without a baseline profile.
tasks.whenTaskAdded {
    if (name.contains("ArtProfile")) {
        enabled = false
    }
}

// AGP 9 built-in Kotlin: configure JVM target without kotlin-android plugin.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(project(":composeApp"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.health.connect)
    implementation(libs.androidx.work.runtime)
}
