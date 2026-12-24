#!/usr/bin/env python3
"""Check that the 64-bit native code in bundles or APKs works on phones with 16 KB memory pages.

https://developer.android.com/guide/practices/page-sizes
"""
import struct
import sys
import zipfile

PAGE = 0x4000
LOAD, RELRO = 1, 0x6474E552


def problems(elf):
    start, size, count = (struct.unpack_from("<Q", elf, 32)[0], *struct.unpack_from("<HH", elf, 54))
    parts = [struct.unpack_from("<IIQQQQQQ", elf, start + i * size) for i in range(count)]
    loads = [p for p in parts if p[0] == LOAD]
    if any(p[7] % PAGE for p in loads):
        yield "is not aligned to 16 KB"
    for relro in (p for p in parts if p[0] == RELRO):
        end = relro[3] + relro[6]
        # The phone makes this part read-only in whole pages, so nothing that changes may share its last page.
        if end % PAGE and not any(p[3] <= relro[3] and p[3] + p[6] == end for p in loads):
            yield "has data on a read-only page"


bad = False
for path in sys.argv[1:]:
    with zipfile.ZipFile(path) as file:
        names = [n for n in file.namelist() if n.endswith(".so") and ("/arm64-v8a/" in n or "/x86_64/" in n)]
        found = [f"{n} {p}" for n in names for p in problems(file.read(n))]
    bad = bad or bool(found)
    print(path, "BAD: " + "; ".join(found) if found else f"OK, {len(names)} native files")
sys.exit(bad or len(sys.argv) < 2)
