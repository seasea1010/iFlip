// SPDX-License-Identifier: GPL-3.0-or-later
// The Android app, built with Gradle so Material Components and its dependencies
// resolve properly. The native and guest parts are staged by scripts/build-apk.sh
// into build/iflip-stage/ and picked up here as jniLibs and assets.
import java.io.File

plugins {
    id("com.android.application")
}

val versionNameProp = providers.environmentVariable("VERSION_NAME").orNull ?: "0.1.0-flip2"
val versionCodeProp = providers.environmentVariable("VERSION_CODE").orNull?.toIntOrNull() ?: 1
val keystore = rootProject.file("build/debug.keystore")

android {
    namespace = "dev.seasea.iflip"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "dev.seasea.iflip"
        minSdk = 26
        targetSdk = 37
        versionCode = versionCodeProp
        versionName = versionNameProp
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        create("iflip") {
            if (keystore.exists()) {
                storeFile = keystore
                storePassword = "android"
                keyAlias = "debug"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug {
            // Debuggable, so that run-as can put the firmware into its data directory.
            isDebuggable = true
            if (keystore.exists()) signingConfig = signingConfigs.getByName("iflip")
            // The .so files are programs the app executes (ikernel, gpu-host, ...):
            // never strip them.
            packaging {
                jniLibs {
                    useLegacyPackaging = true
                    keepDebugSymbols += "**/*.so"
                }
            }
        }
        release {
            isMinifyEnabled = false
            if (keystore.exists()) signingConfig = signingConfigs.getByName("iflip")
            packaging {
                jniLibs {
                    useLegacyPackaging = true
                    keepDebugSymbols += "**/*.so"
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
        isCoreLibraryDesugaringEnabled = true
    }

    sourceSets {
        getByName("main") {
            manifest.srcFile("AndroidManifest.xml")
            java.setSrcDirs(listOf("src"))
            res.setSrcDirs(listOf("res"))
            assets.setSrcDirs(listOf("../build/iflip-stage/assets"))
            jniLibs.setSrcDirs(listOf("../build/iflip-stage/jniLibs"))
        }
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    implementation("com.google.android.material:material:1.14.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    // Shizuku and HiddenApiBypass ship as plain jars in libs/runtime. The bundled
    // androidx-annotation jar is left out: Material brings a newer one and two
    // copies would clash.
    implementation(fileTree("libs/runtime") {
        include("*.jar")
        exclude("androidx-annotation-*.jar")
    })
    compileOnly(project(":hidden-api"))
}
