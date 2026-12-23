plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.pdftools"
    compileSdk = 36
    ndkVersion = "27.1.12297006" // Strips the native code. Without it, the download is bigger.

    defaultConfig {
        applicationId = "dev.mrwick.pdftools"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // One APK per phone type, so a sideloaded APK carries one copy of PDFium.
    splits { abi { isEnable = true; reset(); include("arm64-v8a", "armeabi-v7a", "x86_64") } }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Local test builds only. The Play Store key comes later.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:photos"))
    implementation(project(":shared:pdfium"))
    // Test only. The app itself has no library dependencies.
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
