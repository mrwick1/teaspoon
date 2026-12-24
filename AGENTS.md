# Teaspoon

The working documents are private. They are in the repository `mrwick1/teaspoon-docs`, on our computer in `~/coding/personal/projects/teaspoon-docs`. The files `decisions.md`, `log.md`, `look.md`, `status.md` and `google-play.md` below are in its `docs` folder. Never copy them to this repository.

Read `decisions.md` before you change how an app works.

- Never add the internet permission, analytics or ads.
- The `applicationId` of each app starts with `com.teaspoonapps.`. It can never change after the first upload.
- Add a library only if `decisions.md` gets a new entry that says why.
- Keep each app lean. Each app has a size budget for the arm64 download, and for the PDF apps it is 6 MB. Check it with `apkanalyzer apk download-size`. To go over a budget, add an entry to `decisions.md` that says why.
- Never download a feature inside an app. If a part is big and most people do not need it, make it an add-on app. Ask before you start one.
- Weak phones come first. Before a release, test on Android 8 with 1 GB of memory, 2 cores and a 720p screen, on a strong phone with a new Android, and on one real cheap phone. Measure memory and start time.
- Everyone can use each app. Before a release, do the main job of the app with TalkBack and with the largest text size.
- If an app keeps things that people make, they can export all of them to normal files.
- Follow `look.md` for anything on the screen. All apps share one look. Its code is in `shared/ui`.
- Before you write a part for an app, look in `shared/`. If a second app needs a part, move it there. Put it in the module for its job: `ui`, `files`, `photos`, `scan` or `pdfium`. The first three must not depend on another module, and `scan` must not depend on `pdfium`. After a change in `shared/`, test each app that uses it.
- Make every PDFium call on `Pdfium.thread`.
- When you make a decision, add it to `decisions.md`. When you finish a build, add its measured numbers to `log.md`. When a part changes, change `status.md`. Open the PR for these next to the PR for the code.
- This repository is public. Do not write private details in it.
