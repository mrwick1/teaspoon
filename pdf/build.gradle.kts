plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.pdf"
    defaultConfig {
        applicationId = "com.teaspoonapps.pdf"
        versionCode = 11
        versionName = "0.8"
    }
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:pdfium"))
}
