// Compile-time stand-ins for BYD's framework classes (android.hardware.bydauto.*).
// The real classes live in the head unit's framework; this module is compileOnly and never packaged.
plugins {
    id("com.android.library")
}

android {
    namespace = "com.shomer.bydstubs"
    compileSdk = 35
    defaultConfig { minSdk = 28 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
