plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.pdftools"
    defaultConfig {
        applicationId = "com.teaspoonapps.pdftools"
        versionCode = 1
        versionName = "0.1"
    }
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:photos"))
    implementation(project(":shared:pdfium"))
}
