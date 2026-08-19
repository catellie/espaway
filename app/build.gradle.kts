import java.io.FileInputStream
import java.net.InetAddress
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    // Firebase / Crashlytics — google-services.json must exist in app/ or
    // these tasks fail. See README for Firebase project setup steps.
    id("com.google.gms.google-services")
    id("com.google.firebase.crashlytics")
}

// Helper: short git sha for BuildConfig. Falls back to "unknown" if git isn't
// available (e.g. building from a tarball). Uses providers.exec so the Gradle
// configuration cache can capture the result instead of barring the build.
fun gitShortSha(): String = try {
    val result = providers.exec {
        commandLine("git", "rev-parse", "--short", "HEAD")
        isIgnoreExitValue = true
    }
    result.standardOutput.asText.get().trim().ifEmpty { "unknown" }
} catch (_: Exception) { "unknown" }

fun buildHostName(): String = try {
    InetAddress.getLocalHost().hostName
} catch (_: Exception) { "unknown" }

android {
    namespace = "se.petersson.hasper"
    compileSdk = 36

    defaultConfig {
        applicationId = "se.petersson.hasper"
        minSdk = 28
        targetSdk = 36
        versionCode = 4
        versionName = "0.4.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        @Suppress("UnstableApiUsage")
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += "-DANDROID_STL=c++_shared"
            }
        }

        // Build provenance — readable at runtime via BuildConfig.BUILD_DATE /
        // BUILD_HOST / BUILD_GITSHA. Handy for attributing bug reports from
        // alpha testers to a specific build.
        buildConfigField("long",   "BUILD_DATE",   "${System.currentTimeMillis()}L")
        buildConfigField("String", "BUILD_HOST",   "\"${buildHostName()}\"")
        buildConfigField("String", "BUILD_GITSHA", "\"${gitShortSha()}\"")
    }

    // Release signing config is loaded from app/keystore.properties (gitignored).
    // Debug builds use AGP's default debug keystore. If keystore.properties is
    // missing, the release block below silently omits `signingConfig =` and
    // `./gradlew bundleRelease` will fail with a signing error — intentional,
    // so a half-configured repo can't accidentally ship an unsigned AAB.
    val keystorePropsFile = rootProject.file("app/keystore.properties")
    val keystoreProps = Properties().apply {
        if (keystorePropsFile.exists()) {
            FileInputStream(keystorePropsFile).use { load(it) }
        }
    }
    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps["storeFile"] as String)
                storePassword = keystoreProps["storePassword"] as String
                keyAlias = keystoreProps["keyAlias"] as String
                keyPassword = keystoreProps["keyPassword"] as String
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            // Crashlytics mapping upload is automatic when the plugin is
            // applied; nothing extra needed here.
        }
        debug {
            // Keep debug readable.
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true  // required for the BuildConfigField declarations above
    }

    // Play requires native libraries in the AAB to be stored uncompressed and
    // page-aligned so the system can mmap them at 16KB page boundaries on
    // Pixel 8+ devices. useLegacyPackaging=false does both (it's the AGP
    // default in recent versions; explicit here so this doesn't silently
    // flip back to legacy packaging on a future AGP upgrade).
    packaging {
        jniLibs {
            useLegacyPackaging = false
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
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("org.json:json:20260814")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("com.google.crypto.tink:tink-android:1.23.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("org.yaml:snakeyaml:2.6")
    testImplementation(kotlin("test"))

    // Firebase BOM pins compatible versions across all Firebase deps. Only
    // Crashlytics is used today; adding Analytics later is a single-line add.
    implementation(platform("com.google.firebase:firebase-bom:34.17.0"))
    implementation("com.google.firebase:firebase-crashlytics")
}
