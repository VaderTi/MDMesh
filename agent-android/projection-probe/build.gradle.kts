plugins { alias(libs.plugins.android.application) }

android {
    namespace = "com.mdmesh.projectionprobe"
    compileSdk = 37
    defaultConfig {
        minSdk = 35
        targetSdk = 37
    }
}

androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) {
    it.enable = false
}
