plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.scanner"
    defaultConfig {
        applicationId = "com.teaspoonapps.scanner"
        versionCode = 2
        versionName = "0.2"
    }
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:photos"))
    implementation(project(":shared:pdfium"))
}
