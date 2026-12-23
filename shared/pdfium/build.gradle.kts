// The PDF engine, and the code that opens a PDF or a photo with it.
plugins { id("com.android.library") }

android {
    namespace = "dev.mrwick.pdfium"
    ndkVersion = "27.1.12297006"
    defaultConfig { ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") } } // The ones that fetch-pdfium.sh gets.
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:photos"))
}
