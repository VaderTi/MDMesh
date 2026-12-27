import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// :proto is a pure Kotlin/JVM library — it holds only the serializable wire
// contract and has no Android dependencies, so it can also be unit-tested fast
// and (in principle) shared with a JVM tool.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

tasks.named<KotlinCompile>("compileKotlin") {
    // Incremental compilation can omit top-level declarations from proto.kotlin_module.
    // Kotlin 2.0 does not include this flag in the cache key, so separate old cached outputs explicitly.
    incremental = false
    inputs.property("mdmesh.proto.fullKotlinCompilation", true)
}

tasks.test {
    inputs.files(rootProject.fileTree("../proto/vectors") { include("*.json") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    api(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}
