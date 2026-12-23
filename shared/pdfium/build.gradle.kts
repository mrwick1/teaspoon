// The PDF engine, the view that shows the pages, and the code that turns an image into a page.
plugins { id("com.android.library") }

android {
    namespace = "dev.mrwick.pdfium"
    compileSdk = 36
    ndkVersion = "27.1.12297006"

    defaultConfig {
        minSdk = 26
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") } // The ones that fetch-pdfium.sh gets.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
}

dependencies {
    implementation(project(":shared:ui"))
    // Test only. The apps themselves have no library dependencies.
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
