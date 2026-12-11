plugins { id("com.android.application") }

android {
    namespace = "com.mdmesh.notificationrules"
    compileSdk = 35
    buildFeatures { buildConfig = true }
    defaultConfig {
        applicationId = "com.mdmesh.notificationrules"
        minSdk = 26
        targetSdk = 35
        versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = (project.findProperty("versionName") as String?) ?: "1.0.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    signingConfigs {
        create("release") {
            System.getenv("NOTIFICATION_RELEASE_STORE_FILE")?.let { storeFile = file(it) }
            storePassword = System.getenv("NOTIFICATION_RELEASE_STORE_PASSWORD")
            keyAlias = System.getenv("NOTIFICATION_RELEASE_KEY_ALIAS")
            keyPassword = System.getenv("NOTIFICATION_RELEASE_KEY_PASSWORD")
        }
    }
    buildTypes {
        getByName("release") {
            if (System.getenv("NOTIFICATION_RELEASE_STORE_FILE") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

dependencies { testImplementation("junit:junit:4.13.2") }
