buildscript {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.google\\.android.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.1.20")
        // Android Gradle Plugin only when an Android SDK is present (see settings.gradle.kts).
        val hasAndroidSdk = !System.getenv("ANDROID_HOME").isNullOrBlank() ||
            !System.getenv("ANDROID_SDK_ROOT").isNullOrBlank() ||
            file("local.properties").let { it.exists() && it.readText().contains("sdk.dir") }
        if (hasAndroidSdk) classpath("com.android.tools.build:gradle:8.9.1")
    }
}
