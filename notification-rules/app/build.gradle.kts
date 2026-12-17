import java.time.LocalDate
import java.time.format.DateTimeFormatter

plugins { id("com.android.application") }

android {
    namespace = "com.mdmesh.notificationrules"
    compileSdk = 36
    buildFeatures { buildConfig = true }
    defaultConfig {
        applicationId = "com.mdmesh.notificationrules"
        minSdk = 28
        targetSdk = 36
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
        val buildNumber = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        versionCode = buildNumber
        val buildMonth = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy.MM"))
        versionName = (project.findProperty("versionName") as String?) ?: "$buildMonth.$buildNumber"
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

dependencies {
    val optional = android.sdkDirectory.resolve("platforms/android-${android.compileSdk}/optional")
    androidTestCompileOnly(files(optional.resolve("android.test.base.jar"), optional.resolve("android.test.runner.jar")))
    implementation("com.google.android.material:material:1.14.0")
    testImplementation("junit:junit:4.13.2")
}
