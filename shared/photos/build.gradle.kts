// Reads a photo, cleans it up, and makes a PDF of photos. It does not need the PDF engine.
plugins { id("com.android.library") }

android {
    namespace = "dev.mrwick.photos"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

dependencies {
    // Test only. The engine draws the PDFs that we made. The apps themselves have no library dependencies.
    androidTestImplementation(project(":shared:pdfium"))
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
