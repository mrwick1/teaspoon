#!/bin/sh
# Downloads the pinned PDFium build into shared/pdfium/prebuilt. Run once before the first build.
set -eu
cd "$(dirname "$0")"
release=8218
rm -rf prebuilt
mkdir -p prebuilt

fetch() { # <release arch> <android abi> <sha256>
    tgz=prebuilt/$1.tgz
    curl -sfL -o "$tgz" "https://github.com/bblanchon/pdfium-binaries/releases/download/chromium%2F$release/pdfium-android-$1.tgz"
    echo "$3  $tgz" | sha256sum -c -
    mkdir "prebuilt/$2"
    tar xzf "$tgz" -C "prebuilt/$2"
    rm "$tgz"
}

fetch arm64 arm64-v8a a6c7d074a41e049d61b6ca748fa87baed9da92db2e70f66e84cfd371db425aa3
fetch arm armeabi-v7a 36aa19abd66cdb79d13bb3f4f836a761c97fde44868840e77b5f2ada3785dbb3
fetch x64 x86_64 938d8a941e280c494900a64c81e9b3bb184a71774c02db9973d0040ac38c03b2
