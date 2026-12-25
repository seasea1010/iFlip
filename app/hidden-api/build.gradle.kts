// SPDX-License-Identifier: GPL-3.0-or-later
// Compile-only stubs for hidden Android APIs. These classes must never reach the
// APK's dex; the app depends on this module with compileOnly.
plugins {
    `java-library`
}

val sdkDir = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    ?: "${System.getProperty("user.home")}/dev/env/android-sdk"
val androidJar = listOf("android-37.0", "android-37")
    .map { file("$sdkDir/platforms/$it/android.jar") }
    .firstOrNull { it.exists() }

sourceSets {
    main {
        java.setSrcDirs(listOf("."))
        resources.setSrcDirs(emptyList<String>())
    }
}

dependencies {
    if (androidJar != null) compileOnly(files(androidJar))
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(8)
}
