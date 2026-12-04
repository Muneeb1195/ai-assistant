plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.assistant"
    // Compose 1.12.1 (BOM 2026.09.00) requires API 37+. compileSdk is the
    // "what can I reference" knob; targetSdk 36 below is the behaviour contract.
    compileSdk = 37

    defaultConfig {
        applicationId = "com.assistant"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "0.2.0"
    }

    buildTypes {
        release {
            // Shrinking was off for every build until 2026-10-16. Dex is ~69 MB
            // (Compose + material3-expressive + kotlin-reflect + gson), so this
            // is the single biggest APK win left. Debug stays unminified, so a
            // release-only failure bisects to this block or proguard-rules.pro.
            // ⛔ A release APK has never been device-tested: minify first, then
            // run the full device gate on the release artifact before shipping.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        // Without this Robolectric cannot resolve the app's resources or the
        // Compose theme, and every :app unit test fails on startup rather than
        // on an assertion.
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:common"))
    implementation(project(":core:designsystem"))
    implementation(project(":data:intent"))
    implementation(project(":data:tools"))
    implementation(project(":service:voiceinteraction"))
    implementation(project(":service:llm"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.timber)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // Robolectric exists for the one thing a plain JVM test cannot see: which
    // intent the activity actually *starts*. See MainActivityTest.
    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
