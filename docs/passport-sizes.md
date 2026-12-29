# The sizes in Teaspoon Passport Photo

2026-12-24

The rules behind each size in the app, and where we read them. Check them again a few times a year, and before each release. The code is in [Sizes.kt](../passport/src/main/java/dev/mrwick/passport/Sizes.kt).

| In the app | Size | Head | File | Source |
|---|---|---|---|---|
| India passport | 630 × 810 pixels, 35 × 45 mm | 80–85% of the height | At most 250 KB | The photo rules of the Indian passport office. The limit in KB comes from the embassy in Lima only. |
| US passport or visa | 600 × 600 pixels, 2 × 2 inches | 50–69% | At most 240 KB | travel.state.gov |
| Other countries | 827 × 1063 pixels, 35 × 45 mm | 70–80% | No limit | Common practice. We did not find one official page for all countries. |
| Bank exam (IBPS) | 200 × 230 pixels | 65–80%, our own choice | 20–50 KB | The IBPS notice for probationary officers, CRP PO/MT-XVI |
| Signature for a bank exam (IBPS) | 140 × 60 pixels | None. It is ink on paper. | 10–20 KB | The IBPS notice for probationary officers, CRP PO/MT-XVI: [PDF](https://www.ibps.in/wp-content/uploads/Detailed-Notification_CRP-PO-XVI_Final_V1_30.06.2026.pdf). Read on 2026-12-29. |
| UK passport | None | | | [GOV.UK](https://www.gov.uk/photos-for-passports) |

## What to know

- **India:** the background is white. The rules say that software must not alter the photo. We cut and resize only.
- **US:** the rules say that you must not change a photo with software, phone apps, filters or AI. The app shows this before you take the photo. The website for online renewal cuts the photo itself, so there you send the whole photo. We read these rules in search results, because the site does not let a script open it. Read the page itself before a release.
- **UK:** the rules do not allow a photo that you cut. The app has no UK size. It shows what to do, and a link to the rules.
- **Bank exam:** other exams have other sizes. For those, use your own size.
- **Signature for a bank exam:** the notice says 140 × 60 pixels (preferred) and 10 to 20 KB, in black ink on white paper. We read the PDF itself with `pdftotext` on 2026-12-29. The app only cuts and resizes the photo. It does not clean it or change its colors, and it cannot check that the signature is good.
- KB is 1,000 bytes here. An upload limit can mean 1,000 or 1,024 bytes, and a file under the smaller one fits both. The smallest size of a file uses 1,024 bytes for the same reason.
