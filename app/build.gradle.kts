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
        versionCode = 22
        versionName = "0.19.0"
    }

    // Fixed signing key (GitHub secret) so every build updates in place.
    val ksFile = System.getenv("SHOMER_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (ksFile != null) create("shomer") {
            storeFile = ksFile
            storeType = "pkcs12"
            storePassword = System.getenv("SHOMER_KEYSTORE_PASSWORD")
            keyAlias = "shomer"
            keyPassword = System.getenv("SHOMER_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        debug {
            if (ksFile != null) signingConfig = signingConfigs.getByName("shomer")
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (ksFile != null) "shomer" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        // zrok ships as libzrok.so and must be extracted to disk to run.
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    compileOnly(project(":byd-stubs"))
    // Minimal ADB client: the app connects to the head unit's own adbd to start the core process.
    implementation("dev.mobile:dadb:1.2.10")
    testImplementation("junit:junit:4.13.2")
    // Real org.json on the unit-test classpath: android.jar stubs would hide 401 bodies.
    testImplementation("org.json:json:20240303")
}
