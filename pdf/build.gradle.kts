plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.pdf"
    defaultConfig {
        applicationId = "com.teaspoonapps.pdf"
        versionCode = 12
        versionName = "0.9"
    }
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:pdfium"))
}
