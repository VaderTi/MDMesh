plugins {
    alias(libs.plugins.android.library)
}

java { toolchain.languageVersion.set(JavaLanguageVersion.of(17)) }

android {
    namespace = "com.mdmesh.remote"
    compileSdk = 37

    defaultConfig {
        minSdk = 28
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

dependencies {
    api(project(":proto"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
