plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.shomer.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shomer.app"
        minSdk = 28
        // 29 = the head unit's Android 10. The privileged work runs in the core process
        // (shell UID), so the app itself needs no old-target tricks.
        targetSdk = 29
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Until we have a release key, sign release with the debug key so it installs.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    compileOnly(project(":byd-stubs"))
    // Minimal ADB client: the app connects to the head unit's own adbd to start the core process.
    implementation("dev.mobile:dadb:1.2.10")
    testImplementation("junit:junit:4.13.2")
}
