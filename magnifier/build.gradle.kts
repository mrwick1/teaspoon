plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.magnifier"
    defaultConfig {
        applicationId = "com.teaspoonapps.magnifier"
        versionCode = 2
        versionName = "0.2"
    }
    splits { abi { isEnable = false } } // There is no native code, so one APK fits all phones.
}

dependencies { implementation(project(":shared:ui")) }
