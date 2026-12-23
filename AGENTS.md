# Teaspoon

Read `docs/decisions.md` before you change how an app works.

- Never add the internet permission, analytics or ads.
- Add a library only if `docs/decisions.md` gets a new entry that says why.
- The arm64 download must stay under 6 MB. Check it with `apkanalyzer apk download-size`.
- Weak phones come first. Test on Android 8 with 1 GB of memory, 2 cores and a 720p screen before a release.
- Follow `docs/look.md` for anything on the screen. All apps share one look. Its code is in `shared/ui`.
- Before you write a part for an app, look in `shared/`. If a second app needs a part, move it there. After a change in `shared/`, test each app that uses it.
- Make every PDFium call on `Pdfium.thread`.
- When you make a decision, add it to `docs/decisions.md` in the same PR. When you finish a build, add its measured numbers to `docs/log.md`.
- These files are written to be public. Do not write private details in them.
