# Teaspoon PDF

A small, fast PDF reader for Android. No ads, no tracking, no internet permission.

## Build

You need JDK 17, Android SDK 36 and NDK 27.1.12297006.

    ./fetch-pdfium.sh
    ./gradlew assembleRelease

PDFium comes from [pdfium-binaries](https://github.com/bblanchon/pdfium-binaries). The script pins the version and checks each download.
