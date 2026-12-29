plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.documents"
    defaultConfig {
        applicationId = "com.teaspoonapps.documents"
        versionCode = 5
        versionName = "0.4.1"
    }
    splits { abi { isEnable = false } } // There is no native code, so one APK fits all phones.
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    testImplementation("junit:junit:4.13.2")
}
