plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.scanner"
    defaultConfig {
        applicationId = "com.teaspoonapps.scanner"
        versionCode = 7
        versionName = "0.5.2"
    }
    splits { abi { isEnable = false } } // There is no native code, so one APK fits all phones.
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:photos"))
    implementation(project(":shared:scan"))
}
