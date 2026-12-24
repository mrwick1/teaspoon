plugins { id("com.android.application") }

android {
    namespace = "dev.mrwick.pdftools"
    defaultConfig {
        applicationId = "com.teaspoonapps.pdftools"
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
