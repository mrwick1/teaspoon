#!/bin/sh
# Downloads the pinned PDFium build into shared/pdfium/prebuilt. Run once before the first build.
set -eu
cd "$(dirname "$0")"
release=8230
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

fetch arm64 arm64-v8a ed3c3ea004f2ebba30b1f9f3866a6fdf16895cf2be135a7d276441e10d07cae8
fetch arm armeabi-v7a f570c5c92f8e199fac362122dab1743e7178c1a4670d763ea22b2d504cd31363
fetch x64 x86_64 922abf8b534ad141235f4b8ae42281782b48d7d9d17fc6f91bd290949bc4f1a1
