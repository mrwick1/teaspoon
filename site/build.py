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


def table(title, ours, apps):
    yes = lambda value: '<td class="yes">Yes</td>' if value else "<td>No</td>"
    rows = "".join(f'<tr class="ours"><th scope="row">{name}</th><td>No</td><td>No</td><td>No</td><td>None</td><td>Not yet on Play</td></tr>' for name in ours)
    for app in apps:
        link = f'<a href="https://play.google.com/store/apps/details?id={app["id"]}">{html.escape(app["name"])}</a>'
        rows += f'<tr><th scope="row">{link}</th>{yes(app["ads"])}{yes(app["internet"])}{yes(app["paid"])}<td>{", ".join(app["other"]).capitalize() or "None"}</td><td>{app["installs"]}</td></tr>'
    heads = "".join(f'<th scope="col">{name}</th>' for name in ("App", "Ads", "Internet access", "In-app payments", "Camera, microphone, location, contacts", "Installs"))
    return f'<h2 id="{title.split()[0].lower()}">{title}</h2>\n<div class="scroll" tabindex="0" role="region" aria-label="{title}"><table><thead><tr>{heads}</tr></thead><tbody>{rows}</tbody></table></div>'


ours = {"PDF apps": ["Teaspoon PDF", "Teaspoon PDF Tools"], "Scanner apps": ["Teaspoon Scanner"], "Photo size apps": ["Teaspoon Photo Size"]}
words = {
    "dots": dots(),
    "tables": "\n".join(table(title, ours[title], apps) for title, apps in facts["groups"].items()),
    "shown": sum(map(len, facts["groups"].values())),
    "searches": ", ".join(facts["searches"]),
    "date": day,
    **{name: facts[name] for name in ("apps", "ads", "internet", "neither")},
}
for name in ("index", "compare"):
    page = (site / f"{name}.html").read_text()
    page = re.sub(r"\{icon (\w+)\}", lambda m: icon(m[1]), page)
    (out / f"{name}.html").write_text(re.sub(r"\{(\w+)\}", lambda m: str(words[m[1]]), page))

policy = subprocess.run(["pandoc", "-f", "gfm", "-t", "html", repo / "docs/privacy.md"], capture_output=True, text=True, check=True).stdout
(out / "privacy.html").write_text((site / "privacy.html").read_text().replace("{policy}", policy))

pages = "".join(f"<url><loc>https://teaspoon.mrwick.dev/{page}</loc></url>" for page in ("", "compare", "privacy"))
(out / "sitemap.xml").write_text(f'<?xml version="1.0" encoding="UTF-8"?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">{pages}</urlset>')
