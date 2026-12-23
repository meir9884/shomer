import java.io.File
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Official Cloudflare static linux-arm64, packaged like libzrok.so (extracted, then executed).
val cloudflaredVersion = "2026.12.2"
val cloudflaredSha256 = "4dcab96c353485a9b7f3919c2762f2875560553469460c821a696b6f16e2d947"
val cloudflaredOut = layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/libcloudflared.so")

fun sha256Hex(f: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { ins ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = ins.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { b -> "%02x".format(b) }
}

tasks.register("fetchCloudflared") {
    outputs.file(cloudflaredOut)
    doLast {
        val dest = cloudflaredOut.asFile
        dest.parentFile.mkdirs()
        if (dest.exists() && sha256Hex(dest) == cloudflaredSha256) return@doLast
        val url = "https://github.com/cloudflare/cloudflared/releases/download/$cloudflaredVersion/cloudflared-linux-arm64"
        dest.outputStream().use { out ->
            uri(url).toURL().openStream().use { it.copyTo(out) }
        }
        val got = sha256Hex(dest)
        if (got != cloudflaredSha256) {
            dest.delete()
            throw GradleException("cloudflared SHA-256 mismatch: $got")
        }
        dest.setExecutable(true, false)
    }
}

tasks.named("preBuild").configure { dependsOn("fetchCloudflared") }

android {
    namespace = "com.shomer.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shomer.app"
        minSdk = 28
        // 29 = the head unit's Android 10. The privileged work runs in the core process
        // (shell UID), so the app itself needs no old-target tricks.
        targetSdk = 29
        versionCode = 57
        versionName = "0.29.1"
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
        // zrok and cloudflared ship as lib*.so and must be extracted to disk to run.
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
    testImplementation("org.mockito:mockito-core:5.14.2")
    // Real org.json on the unit-test classpath: android.jar stubs would hide 401 bodies.
    testImplementation("org.json:json:20240303")
}
