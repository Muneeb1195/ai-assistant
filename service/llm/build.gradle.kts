plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.assistant.llm"
    compileSdk = 37

    defaultConfig {
        minSdk = 33
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Pure-JVM modules stay on the compile classpath transitively.
    api(project(":core:model"))
    api(project(":core:common"))
    api(project(":data:intent"))
    api(project(":data:tools"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.timber)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    // The runtime itself. API is young (v0.18), so everything is wrapped
    // behind our own LlmEngine interface — see Engine.kt.
    //
    // The Kotlin classes come from a LOCALLY PATCHED copy of litertlm-android
    // 0.18.0, not the Maven artifact: the shipped `liblitertlm_jni.so` is built
    // without the Google Tensor NPU backend, so `Backend.NPU(...)` is rejected by
    // the runtime itself with `INVALID_ARGUMENT: Not recognized backend: 5`
    // (thrown from runtime/engine/engine_settings.cc). The published AAR is
    // 21 MiB; the rebuilt one is 51 MiB because it links every executor
    // including llm_litert_npu_compiled_model_executor.
    //
    // Built from the LiteRT-LM repo at the AAR's own pinned LiteRT commit, then
    // the .so swapped for `jni/arm64-v8a/liblitertlm_jni.so`.
    //
    // The AAR is split in two because AGP forbids a local .aar in a *library*
    // module: classes are consumed as a jar, natives via jniLibs below. A
    // file() dependency does not resolve transitively, so the POM's runtime deps
    // are repeated here (gson, kotlin-reflect; coroutines is declared above).
    //
    // `src/main/jniLibs/arm64-v8a` holds TWO byte-identical 10 MB EdgeTPU
    // libraries (`libedgetpu_litert.so` and `libedgetpu_util.so`, same sha256).
    // Both names must stay: the dispatch lib dlopens `libedgetpu_litert.so` by
    // name, and that file declares DT_NEEDED `libedgetpu_util.so`, which pulls
    // in the second copy. Deleting either breaks the NPU load.
    implementation(files("$rootDir/gradle/patched-libs/litertlm-0.18.0-classes.jar"))
    implementation(libs.gson)
    implementation(libs.kotlin.reflect)

    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
}
