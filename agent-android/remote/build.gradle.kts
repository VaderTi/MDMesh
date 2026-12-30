plugins {
    alias(libs.plugins.android.library)
}

java { toolchain.languageVersion.set(JavaLanguageVersion.of(17)) }

android {
    namespace = "com.mdmesh.remote"
    compileSdk = 37

    defaultConfig {
        minSdk = 35
    }

    testOptions.unitTests.all { it.inputs.file(rootProject.file("../proto/vectors/support-file.json")) }
    testOptions.unitTests.all { it.inputs.file(rootProject.file("../proto/vectors/support-ice.json")) }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

dependencies {
    api(project(":proto"))
    implementation(libs.webrtc.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
