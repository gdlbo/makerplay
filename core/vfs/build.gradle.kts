plugins {
    id("makerplay.jvm.library")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":core:codec"))
    implementation(libs.kotlinx.serialization.json)
    testImplementation(project(":fixtures"))
    testImplementation(libs.junit)
}