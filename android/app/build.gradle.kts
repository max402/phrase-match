import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// The repository's shared contract fixtures, referenced directly (read-only)
// from the JVM unit test resources and the instrumentation test assets.
// The directory itself is the source root, so wire/, seed/, fake/ and any
// future mobile/ path is preserved verbatim. Application resources never
// see these files.
val contractFixtures: File = rootDir.parentFile.resolve("contract/fixtures")
require(contractFixtures.isDirectory) {
    "Contract fixtures directory not found at $contractFixtures"
}

android {
    namespace = "dev.phrasematch.android"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "dev.phrasematch.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets["test"].resources.srcDir(contractFixtures)
    sourceSets["androidTest"].assets.srcDir(contractFixtures)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Room's schema exporter writes the versioned database description next to
// the sources (android/app/schemas/<database class>/1.json), where the
// migration tooling and reviewers can diff it. The file is committed so
// reviewers see schema changes; Room rejects a mismatched or unmigrated
// database when it is opened.
ksp {
    arg("room.schemaLocation", projectDir.resolve("schemas").toString())
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.navigation.compose)
    implementation(libs.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    // Room 2.7 merged the Flow/suspend KTX surface into room-runtime, and
    // 2.8.5 is the newest line whose AAR metadata stays below this project's
    // compileSdk 36 (room-runtime declares minCompileSdk 34).
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)

    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.mockwebserver)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.espresso.core)
    // The persistence tests run on-device: Room's migration test helpers and
    // runTest/UnconfinedTestDispatcher for the Flow-shaped CardStore reads.
    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.coroutines.test)
}
