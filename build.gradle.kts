// Root build for the assistant.
//
// Two worlds in one build:
//   * pure-JVM modules (:core:model, :core:common, :data:intent) apply kotlin-jvm
//     and are what the golden NLU suite runs against — milliseconds, no device.
//   * Android modules apply com.android.application / com.android.library.
//
// AGP 9 has built-in Kotlin, so Android modules deliberately do NOT apply
// org.jetbrains.kotlin.android. See developer.android.com/build/migrate-to-built-in-kotlin.

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
}

// Shared defaults for the pure-JVM modules only. Android modules configure
// their own JVM target, because AGP 9 owns the Kotlin compilation there.
subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
            compilerOptions {
                jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            }
        }
    }

    tasks.withType<Test>().configureEach {
        useJUnit()
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}
