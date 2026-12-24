plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.pdf"
    defaultConfig {
        applicationId = "com.teaspoonapps.pdf"
        versionCode = 15
        versionName = "0.12"
    }
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:photos"))
    implementation(project(":shared:scan"))
    implementation(project(":shared:pdfium"))
}
