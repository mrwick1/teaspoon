plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.photosize"
    defaultConfig {
        applicationId = "com.teaspoonapps.photosize"
        versionCode = 8
        versionName = "0.7.1"
    }
    splits { abi { isEnable = false } } // There is no native code, so one APK fits all phones.
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:photos"))
}
