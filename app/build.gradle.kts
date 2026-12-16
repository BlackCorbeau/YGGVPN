import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.Sync

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    id("maven-publish")
}

// Release signing is enabled only when the CI (or local environment) provides
// all required values. Pull requests from forks can still build an unsigned
// APK because GitHub does not expose repository secrets to those workflows.
val releaseKeystorePath = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull
val releaseKeystorePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull

val hasReleaseSigning = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).all { !it.isNullOrBlank() }

// Give every CI build a higher Android versionCode so users can install
// subsequent APKs as updates. Local builds keep the versionCode below.
val ciRunNumber = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull
val ciRunAttempt = providers.environmentVariable("GITHUB_RUN_ATTEMPT").orElse("1").get()
val ciVersionCode = ciRunNumber?.toLongOrNull()?.let { runNumber ->
    val attempt = ciRunAttempt.toLongOrNull() ?: 1L
    val value = runNumber * 1000L + attempt
    require(value in 1L..2_100_000_000L) {
        "Generated Android versionCode $value is outside the supported range."
    }
    value.toInt()
}

android {
    namespace = "com.example.vpnygg"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.vpnygg"
        minSdk = 24
        targetSdk = 36
        versionCode = ciVersionCode ?: 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }

        // The bundled native cores (Mihomo + Yggstack) are built for arm64
        // only. Keeping one ABI also avoids shipping unusable 32-bit code.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(checkNotNull(releaseKeystorePath))
                storePassword = checkNotNull(releaseKeystorePassword)
                keyAlias = checkNotNull(releaseKeyAlias)
                keyPassword = checkNotNull(releaseKeyPassword)
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }

            optimization {
                enable = true
                // Do not use R8's experimental packageScope here. With only
                // androidx/kotlin/kotlinx optimized while this app's code is
                // left out of scope, R8 can make optimized Kotlin classes
                // package-private, and calls from the app fail at runtime with
                // IllegalAccessError (for example in Application.isYggProcess).
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        // AIDL is not used: the :ygg Binder protocol is hand-written so the
        // build does not depend on the SDK aidl binary (unusable on NixOS).
        aidl = false
        compose = true
        buildConfig = true
    }
    packaging {
        // Both native cores are loaded by absolute path from
        // ApplicationInfo.nativeLibraryDir (Mihomo's facade verifies the file
        // exists before System.load). Legacy packaging extracts the .so files
        // so that path is real; the library still works with uncompressed
        // libs, but the path check would fail.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    // Native VPN cores. Both AARs live in app/libs so the build is
    // reproducible without network access. Mihomo is GPL-3.0; Yggstack is
    // built from DrewCyber/yggstack with the AT-014 socket-protect patch.
    implementation(files("libs/libmihomo-android.aar"))
    implementation(files("libs/yggstack.aar"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.snakeyaml)
    implementation(libs.bouncycastle)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

// Publish the APK as a Maven artifact in GitHub Packages.
// Gradle's Maven repository format is used because GitHub Packages does not
// provide a generic file-storage registry for arbitrary binaries.
val releaseApkDirectory = layout.buildDirectory.dir("outputs/apk/release")
val publishApkFile = layout.buildDirectory.file("publish/vpnygg.apk")

val prepareReleaseApkForPublishing = tasks.register<Sync>("prepareReleaseApkForPublishing") {
    dependsOn("assembleRelease")

    from(releaseApkDirectory) {
        include("*.apk")
        rename { "vpnygg.apk" }
    }
    into(layout.buildDirectory.dir("publish"))

    doFirst {
        val apkFiles = fileTree(releaseApkDirectory.get().asFile) {
            include("*.apk")
        }.files

        check(apkFiles.size == 1) {
            "Expected exactly one release APK in ${releaseApkDirectory.get().asFile}, " +
                "found ${apkFiles.size}."
        }
    }
}

val packageRunNumber = ciRunNumber ?: "local"
val packageVersion = "${android.defaultConfig.versionName ?: "1.0"}-ci.$packageRunNumber.$ciRunAttempt"

publishing {
    publications {
        create<MavenPublication>("releaseApk") {
            groupId = "io.github.blackcorbeau"
            artifactId = "vpnygg"
            version = packageVersion

            artifact(publishApkFile) {
                extension = "apk"
                builtBy(prepareReleaseApkForPublishing)
            }

            pom {
                name.set("VPNYGG Android APK")
                description.set("VPNYGG Android application")
                url.set("https://github.com/BlackCorbeau/YGGVPN")
            }
        }
    }

    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/BlackCorbeau/YGGVPN")

            credentials {
                username = providers.environmentVariable("GITHUB_ACTOR").orElse("").get()
                password = providers.environmentVariable("GITHUB_TOKEN").orElse("").get()
            }
        }
    }
}
