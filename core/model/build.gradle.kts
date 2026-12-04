// :core:model — pure JVM shared domain types.
// ZERO android.* imports, always. This is a hard project rule.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(libs.kotlin.stdlib)
    api(libs.kotlinx.serialization.core)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    testImplementation(libs.truth)
}
