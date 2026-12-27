plugins {
    alias(libs.plugins.android.library)
}

java { toolchain.languageVersion.set(JavaLanguageVersion.of(17)) }

android {
    namespace = "com.mdmesh.kiosk"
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
    api(project(":devicepolicy"))
    // NOTE: :kiosk must NOT depend on :policy. KioskResult is defined locally
    // (see KioskController.kt) to keep this module independent of :policy.
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.junit)
    // Robolectric: the guard's device calls on the framework's DevicePolicyManager shadow.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
