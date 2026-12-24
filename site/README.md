# Website

The page at https://teaspoon.mrwick.dev. It is plain HTML and CSS, with no script and nothing from other sites.

    python3 site/build.py
    rsync -r --delete site/out/ <server>:<folder of the site>

You need Python 3 and pandoc. The privacy page comes from [docs/privacy.md](../docs/privacy.md), and the icons come from the apps. After a change to one of them, build and copy the site again. If the look of an app changes, make a new screenshot.

- The comparison comes from `compare.json`: what Google Play said about each app on the date in the file. To update it, read the pages again and change the date.
- `979810f9dd0a927c0f355d484b0677e3.txt` is a public key for IndexNow. It lets us tell Bing about a new or changed page without an account: `curl "https://www.bing.com/indexnow?url=<page>&key=979810f9dd0a927c0f355d484b0677e3"`.
- `share.png` is the picture that other sites show with a link. It is a screenshot of the top of the homepage.
- The screenshots are from an emulator with a file that we made. The photo of the Earth is by NASA, in the public domain.
- `googlea935a9e2c5c9bc04.html` proves to Google that the site is ours. Do not delete it.
- The font is [Gabarito](https://github.com/naipefoundry/gabarito), under the [SIL Open Font License](https://openfontlicense.org).
