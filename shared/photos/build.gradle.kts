// Reads a photo, cleans it up, and makes a PDF of photos. It does not need the PDF engine.
plugins { id("com.android.library") }

android { namespace = "dev.mrwick.photos" }

dependencies {
    // Test only. The engine draws the PDFs that we made.
    androidTestImplementation(project(":shared:pdfium"))
}
