# Teaspoon

Small Android apps. Each one does one job.

- No ads.
- No tracking and no analytics.
- No internet permission. Android shows this, so you can check it yourself.
- A short [privacy policy](docs/privacy.md). It says what each app keeps on your phone, and how to delete it.
- Small downloads that open fast, also on a cheap or old phone.
- Made for everyone, also with a screen reader or large text. Each release must [pass a test](docs/decisions.md#20-the-rules-for-every-app) for this.

| App | Job | State |
|---|---|---|
| [Teaspoon PDF](pdf) | Read a PDF | In progress |
| [Teaspoon PDF Tools](tools) | Combine PDFs and photos, move, turn or delete pages, fill in forms, write, sign, draw or highlight on a page, make a PDF smaller, and lock or unlock it | In progress |
| [Teaspoon Scanner](scanner) | Take photos of papers and make one PDF | In progress |
| [Teaspoon Photo Size](photo) | Make photos smaller than a size that you choose | In progress |
| [Teaspoon Passport Photo](passport) | Cut a photo to the size for a passport, a visa or an exam, and make a sheet to print | In progress |
| [Teaspoon Magnifier](magnifier) | Read small print in large letters and strong colors, with the camera | In progress |

The apps share these parts:

- [shared/ui](shared/ui): the look. Every app uses it.
- [shared/files](shared/files): the list of recent files, the file picker, saving and sharing.
- [shared/photos](shared/photos): the code that reads a photo, cleans it up and turns photos into a PDF.
- [shared/pdfium](shared/pdfium): the PDF engine, and the code that opens a PDF with it. It is most of the download size, so only an app that needs it uses it.

The website is https://teaspoon.mrwick.dev. Its files are in [site](site). The Google Play pages are in [store](store).

We build this in the open. [Status](docs/status.md) says where each part is and what is left. [Decisions](docs/decisions.md) says what we chose and why. [Log](docs/log.md) says what we built and measured. [Google Play](docs/google-play.md) says what we answer in the forms of the store.

## Build

You need JDK 17, Android SDK 36, NDK 27.1.12297006 and CMake 3.22.1.

    shared/pdfium/fetch-pdfium.sh
    ./gradlew :pdf:assembleRelease :tools:assembleRelease :scanner:assembleRelease :photo:assembleRelease :passport:assembleRelease :magnifier:assembleRelease

These APKs have the debug key, so they are only for tests. For Google Play, give the build the upload key and make bundles:

    export TEASPOON_UPLOAD_KEY=<path of the key file> TEASPOON_UPLOAD_PASSWORD=<password>
    ./gradlew --no-configuration-cache :pdf:bundleRelease :tools:bundleRelease :scanner:bundleRelease :photo:bundleRelease :passport:bundleRelease :magnifier:bundleRelease

PDFium comes from [pdfium-binaries](https://github.com/bblanchon/pdfium-binaries). The script pins the version and checks each download.

## License

Teaspoon is free software under the [GNU General Public License, version 3](LICENSE). PDFium has its own [license](https://pdfium.googlesource.com/pdfium/+/refs/heads/main/LICENSE).
