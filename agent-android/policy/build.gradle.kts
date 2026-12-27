plugins {
    alias(libs.plugins.android.library)
}

java { toolchain.languageVersion.set(JavaLanguageVersion.of(17)) }

android {
    namespace = "com.mdmesh.policy"
    compileSdk = 37

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

dependencies {
    api(project(":proto"))
    api(project(":devicepolicy"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}

// TogglePolicyWiringTest scans every module's production sources: make them test inputs, so a change in
// another module (the Hilt wiring in :app) re-runs it instead of leaving it UP-TO-DATE.
tasks.withType<Test>().configureEach {
    inputs.files(
        rootProject.fileTree(rootProject.projectDir) { include("*/src/main/**/*.kt", "*/src/main/**/*.java") },
    ).withPropertyName("productionSources").withPathSensitivity(PathSensitivity.RELATIVE)
}
