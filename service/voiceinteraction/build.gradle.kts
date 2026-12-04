plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.assistant.voiceinteraction"
    // Compose 1.12.1 (BOM 2026.09.00) requires API 37+. compileSdk is the
    // "what can I reference" knob; targetSdk 36 below is the behaviour contract.
    compileSdk = 37

    defaultConfig {
        minSdk = 33
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    // Robolectric needs the merged resources to inflate the theme.
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core:model"))
    api(project(":core:common"))
    api(project(":data:intent"))
    api(project(":data:tools"))
    api(project(":service:llm"))
    implementation(project(":core:designsystem"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.timber)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // CommandPipeline's KDoc promises this module stays testable with fake
    // executors "once :service:voiceinteraction grows a test source set". The
    // cascade exists now, so the set does too. The assertions that matter are
    // ordering ones — that Tier 1 is only consulted after Tier 0 declines —
    // and those are invisible in the UI, which renders only the winning tier.
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    testImplementation(libs.truth)
    // runTest drives the suspend `ChatHandler.answer` without a real dispatcher,
    // so the tier is testable without the 36 s model load it wraps.
    testImplementation(libs.kotlinx.coroutines.test)

    // Robolectric is here for the wiring test the plain-JVM suite cannot see.
    // `CommandPipeline`'s third parameter defaults to null, so a call site that
    // forgets the Tier 1 handler compiles silently — which is exactly how the
    // voice session shipped with Tier 0 only for two days. Only a test that
    // constructs the real ViewModel and drives an utterance through it catches
    // that, and the ViewModel is an AndroidViewModel holding a TextToSpeech.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
