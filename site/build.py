#!/usr/bin/env python3
"""Makes the website in site/out. The privacy page comes from docs/privacy.md, and the icons come from the apps."""
import html, json, pathlib, re, shutil, subprocess
import xml.etree.ElementTree as ET

site = pathlib.Path(__file__).parent
repo, out = site.parent, site / "out"
A = "{http://schemas.android.com/apk/res/android}"


def shape(node):
    get = lambda name, other=None: node.get(A + name, other)
    if node.tag == "group":
        x, y, px, py = (float(get(n, 0)) for n in ("translateX", "translateY", "pivotX", "pivotY"))
        move = f"translate({x + px} {y + py}) scale({get('scaleX', 1)} {get('scaleY', 1)}) translate({-px} {-py})"
        return f'<g transform="{move}">{"".join(map(shape, node))}</g>'
    fill = f'fill="currentColor" fill-opacity="{get("fillAlpha", 1)}"' if get("fillColor") else 'fill="none"'
    if get("fillType") == "evenOdd":
        fill += ' fill-rule="evenodd"'
    if get("strokeColor"):
        fill += f' stroke="currentColor" stroke-opacity="{get("strokeAlpha", 1)}" stroke-linecap="round" stroke-width="{get("strokeWidth")}"'
    return f'<path {fill} d="{get("pathData")}"/>'


def icon(app):
    drawing = ET.parse(repo / app / "src/main/res/drawable/icon_front.xml").getroot()
    return f'<svg class="icon" viewBox="18 18 72 72" aria-hidden="true">{"".join(map(shape, drawing))}</svg>'


shutil.rmtree(out, ignore_errors=True)
shutil.copytree(site / "static", out)
facts = json.loads((site / "compare.json").read_text())
day = "{2} December {0}".format(*facts["date"].split("-")) if "-12-" in facts["date"] else facts["date"]


def dots():
    """One dot for each app: ads, then no ads but internet, then neither."""
    ads, neither = facts["ads"], facts["neither"]
    kinds = [("ads", ads, "show ads"), ("net", facts["apps"] - ads - neither, "no ads, but ask for internet access"), ("none", neither, "neither")]
    marks = "".join(f'<i class="{kind}"></i>' * count for kind, count, _ in kinds)
    key = "".join(f'<li><i class="{kind}"></i><b>{count}</b> {text}</li>' for kind, count, text in kinds)
    return f'<div class="dots" aria-hidden="true">{marks}</div>\n<ul class="key">{key}</ul>'


def table(title, apps):
    yes = lambda value: '<td class="yes">Yes</td>' if value else "<td>No</td>"
    rows = "".join(f'<tr class="ours"><th scope="row"><a href="/{page}">{name}</a></th><td>No</td><td>No</td><td>No</td><td>{other}</td><td>Not yet on Play</td></tr>' for name, page, other in ours[title])
    for app in apps:
        link = f'<a href="https://play.google.com/store/apps/details?id={app["id"]}">{html.escape(app["name"])}</a>'
        rows += f'<tr><th scope="row">{link}</th>{yes(app["ads"])}{yes(app["internet"])}{yes(app["paid"])}<td>{", ".join(app["other"]).capitalize() or "None"}</td><td>{app["installs"]}</td></tr>'
    heads = "".join(f'<th scope="col">{name}</th>' for name in ("App", "Ads", "Internet access", "In-app payments", "Camera, microphone, location, contacts", "Installs"))
    return f'<div class="scroll" tabindex="0" role="region" aria-label="{title}"><table><thead><tr>{heads}</tr></thead><tbody>{rows}</tbody></table></div>'


def count(apps):
    return {"count": len(apps), "ads": sum(app["ads"] for app in apps), "internet": sum(app["internet"] for app in apps), "neither": sum(not app["ads"] and not app["internet"] for app in apps)}


def fill(text, words):
    text = re.sub(r"\{icon (\w+)\}", lambda m: icon(m[1]), text)
    return re.sub(r"\{(\w+)\}", lambda m: str(words[m[1]]), text)


def markdown(text):
    return subprocess.run(["pandoc", "-f", "gfm", "-t", "html", "--wrap=none"], input=text, capture_output=True, text=True, check=True).stdout


# Our own rows: the name, the page, and what the app asks for.
ours = {
    "PDF apps": [("Teaspoon PDF", "pdf", "None")],
    "Word apps": [("Teaspoon Documents", "documents", "None")],
    "Scanner apps": [("Teaspoon Scanner", "scanner", "None"), ("Teaspoon PDF", "pdf", "None")],
    "Photo size apps": [("Teaspoon Photo Size", "photo-size", "None")],
    "Passport photo apps": [("Teaspoon Passport Photo", "passport-photo", "None")],
    "Magnifier apps": [("Teaspoon Magnifier", "magnifier", "Camera")],
}
layout = (site / "page.html").read_text()
urls, summary = ["", "compare", "privacy"], {}
for file in sorted((site / "pages").glob("*.md")):
    head, body = file.read_text().split("\n\n", 1)
    page = dict(line.split(": ", 1) for line in head.splitlines())
    if "group" in page:
        apps = facts["groups"][page["group"]]
        numbers = count(apps)
        assert f"{numbers['count']} Android" in page["description"], f"{file.name}: the description has an old number of apps"
        summary[page["group"]] = f'<tr><th scope="row"><a href="/{file.stem}">{page["group"]}</a></th>' + "".join(f"<td>{numbers[name]}</td>" for name in ("count", "ads", "internet", "neither")) + "</tr>"
        before, after = markdown(fill(body.replace("{table}", "TABLE"), {**numbers, "date": day})).split("<p>TABLE</p>")
        made = '<p>We make Teaspoon, so we are not neutral. <a href="/compare">How we made this list, and how to check an app yourself</a>.</p>'
        main = f'<div class="text">{before}</div>\n{table(page["group"], apps)}\n<div class="text">{after}{made}</div>'
        kind = "compare"
    else:
        top, rest = markdown(body).split("<table>", 1)
        rest = re.sub(r"<thead>.*?</thead>", "", rest, count=1, flags=re.S)
        names, alts = page["images"].split(), page["alt"].split(" | ")
        images = "".join(f'<img src="{name}.webp" width="600" height="996" alt="{html.escape(alt)}">' for name, alt in zip(names, alts, strict=True))
        main = f'<section class="hero"><div>{icon(page["app"])}{top}</div><div class="screens">{images}</div></section>\n<div class="text"><table class="facts-table">{rest}</div>'
        kind = f'product {page["app"]}'
    words = {"title": page["title"], "description": page["description"], "url": file.stem, "kind": kind, "main": main}
    (out / f"{file.stem}.html").write_text(re.sub(r"\{(\w+)\}", lambda m: words[m[1]], layout))
    urls.append(file.stem)

words = {
    "dots": dots(),
    "summary": "".join(summary[title] for title in ours),
    "shown": len({app["id"] for apps in facts["groups"].values() for app in apps}),
    "searches": ", ".join(facts["searches"]),
    "date": day,
    **{name: facts[name] for name in ("apps", "ads", "internet", "neither")},
}
for name in ("index", "compare"):
    (out / f"{name}.html").write_text(fill((site / f"{name}.html").read_text(), words))

policy = subprocess.run(["pandoc", "-f", "gfm", "-t", "html", repo / "docs/privacy.md"], capture_output=True, text=True, check=True).stdout
(out / "privacy.html").write_text((site / "privacy.html").read_text().replace("{policy}", policy))

pages = "".join(f"<url><loc>https://teaspoon.mrwick.dev/{page}</loc></url>" for page in urls)
(out / "sitemap.xml").write_text(f'<?xml version="1.0" encoding="UTF-8"?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">{pages}</urlset>')
