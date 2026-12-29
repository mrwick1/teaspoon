plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.passport"
    defaultConfig {
        applicationId = "com.teaspoonapps.passportphoto"
        versionCode = 4
        versionName = "0.3.1"
    }
    splits { abi { isEnable = false } } // There is no native code, so one APK fits all phones.
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:photos"))
}
