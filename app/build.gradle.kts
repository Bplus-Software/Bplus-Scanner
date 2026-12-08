plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.bplus.scanner"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.bplus.scanner"
        minSdk = 24
        targetSdk = 35
        versionCode = 15
        versionName = "1.0.14"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    val ks = System.getenv("BPLUS_KEYSTORE")
    if (ks != null) {
        signingConfigs {
            create("rel") {
                storeFile = file(ks)
                storePassword = System.getenv("BPLUS_KS_PASS")
                keyAlias = "bplus"
                keyPassword = System.getenv("BPLUS_KS_PASS")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (ks != null) signingConfig = signingConfigs.getByName("rel")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = false } }
    androidResources { noCompress += "traineddata" }
}
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.camera:camera-core:1.3.1")
    implementation("androidx.camera:camera-camera2:1.3.1")
    implementation("androidx.camera:camera-lifecycle:1.3.1")
    implementation("androidx.camera:camera-view:1.3.1")
    implementation("com.github.adaptech-cz.Tesseract4Android:tesseract4android:4.8.0")
}
