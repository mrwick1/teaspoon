import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.LibraryExtension

plugins {
    id("com.android.application") version "9.1.0" apply false
    id("com.android.library") version "9.1.0" apply false
}

// What all modules have in common. The build file of a module has only what is special about it.
subprojects {
    fun addTestLibraries() {
        // Test only. The apps themselves have no library dependencies.
        dependencies.add("androidTestImplementation", "androidx.test.ext:junit:1.2.1")
        dependencies.add("androidTestImplementation", "androidx.test:runner:1.6.2")
    }

    plugins.withId("com.android.library") {
        extensions.configure<LibraryExtension> {
            compileSdk = 36
            defaultConfig {
                minSdk = 26
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
        }
        addTestLibraries()
    }

    plugins.withId("com.android.application") {
        extensions.configure<ApplicationExtension> {
            compileSdk = 36
            ndkVersion = "27.1.12297006" // Strips the native code. Without it, the download is bigger.

            defaultConfig {
                minSdk = 26
                targetSdk = 36
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }

            // One APK per phone type, so a sideloaded APK carries one copy of PDFium. A bundle for Google Play has all types, and Google splits it.
            val bundle = gradle.startParameter.taskNames.any { it.contains("bundle", ignoreCase = true) }
            splits { abi { isEnable = !bundle; reset(); include("arm64-v8a", "armeabi-v7a", "x86_64") } }

            // The key for Google Play is not in this repository. Without it, a release build has the debug key, and Google Play refuses that.
            val key = providers.environmentVariable("TEASPOON_UPLOAD_KEY").orNull
            if (key != null) signingConfigs.create("upload") {
                storeFile = file(key)
                storePassword = providers.environmentVariable("TEASPOON_UPLOAD_PASSWORD").get()
                keyAlias = "upload"
                keyPassword = storePassword
            }

            buildTypes {
                release {
                    isMinifyEnabled = true
                    isShrinkResources = true
                    proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
                    signingConfig = signingConfigs.getByName(if (key != null) "upload" else "debug")
                }
            }
        }
        addTestLibraries()
    }
}
