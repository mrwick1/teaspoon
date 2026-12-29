plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.magnifier"
    defaultConfig {
        applicationId = "com.teaspoonapps.magnifier"
        versionCode = 4
        versionName = "0.3.1"
    }
    splits { abi { isEnable = false } } // There is no native code, so one APK fits all phones.
}

dependencies { implementation(project(":shared:ui")) }
