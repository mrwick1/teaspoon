plugins { id("com.android.library") }

android {
    namespace = "dev.mrwick.scan"
    resourcePrefix = "scan_" // An app replaces a resource of the same name, and then this module breaks.
}

dependencies {
    implementation(project(":shared:ui"))
    implementation(project(":shared:files"))
    implementation(project(":shared:photos"))
}
