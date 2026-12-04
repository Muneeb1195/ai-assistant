// :data:intent — the device-free brain. Tool registry, Tier 0 router,
// slot classification and the golden fixture suite.
//
// ZERO android.* imports, always. Everything here runs as a plain JVM
// unit test in milliseconds, which is the whole point of Phase 1.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":core:model"))
    api(project(":core:common"))
    api(libs.kotlin.stdlib)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    testImplementation(libs.truth)
}
