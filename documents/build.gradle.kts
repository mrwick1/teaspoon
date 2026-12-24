plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.documents"
    defaultConfig {
        applicationId = "com.teaspoonapps.documents"
        versionCode = 1
        versionName = "0.1"
    }
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    testImplementation("junit:junit:4.13.2")
}
