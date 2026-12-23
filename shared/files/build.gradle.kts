// The files that you open and save: the list of recent files, the file picker and sharing. It knows nothing about PDFs inside.
plugins { id("com.android.library") }

android {
    namespace = "dev.mrwick.files"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

dependencies {
    // Test only. The apps themselves have no library dependencies.
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
