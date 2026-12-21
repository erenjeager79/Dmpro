import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
}

android {
    namespace = "com.dmpro.ytplugin"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    defaultConfig {
        applicationId = "com.dmpro.ytplugin"
        minSdk = 26
        targetSdk = 37
        versionCode = 4
        versionName = "0.2.2"
    }
    signingConfigs {
        register("dmpro") {
            storeFile = rootProject.file("signing/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("dmpro")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("dmpro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:5.5.0")
    // GPL-3.0 library (TeamNewPipe). This module ships as a SEPARATE APK so the
    // main DMPro APK (Apache-2.0) never links GPL code — the IPC boundary is the
    // license boundary. See LICENSE in this module.
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")
}
