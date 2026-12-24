#!/usr/bin/env python3
"""Makes the website in site/out. The privacy page comes from docs/privacy.md, and the icons come from the apps."""
import pathlib, re, shutil, subprocess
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
page = (site / "index.html").read_text()
(out / "index.html").write_text(re.sub(r"\{icon (\w+)\}", lambda m: icon(m[1]), page))

policy = subprocess.run(["pandoc", "-f", "gfm", "-t", "html", repo / "docs/privacy.md"], capture_output=True, text=True, check=True).stdout
(out / "privacy.html").write_text((site / "privacy.html").read_text().replace("{policy}", policy))
