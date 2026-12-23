plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.scanner"
    defaultConfig {
        applicationId = "com.teaspoonapps.scanner"
        versionCode = 3
        versionName = "0.3"
    }
    splits { abi { isEnable = false } } // There is no native code, so one APK fits all phones.
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:photos"))
}
