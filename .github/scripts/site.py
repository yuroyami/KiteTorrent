#!/usr/bin/env python3
"""Check a built site: the API reference has the types of both libraries, and links into it lead somewhere.

    site.py FOLDER    the folder that is uploaded, with the API reference in api/
"""
from html import unescape
from pathlib import Path
import re
import sys
from urllib.parse import unquote

OWN = "https://yuroyami.github.io/KiteTorrent/"
# One type of each library. Without its page the reference is not one, whatever the exit code said.
TYPES = ("kitetorrent/io.github.yuroyami.kitetorrent.torrent/-magnet-link/index.html",
         "kitetorrent-session/io.github.yuroyami.kitetorrent.session.engine/-kite-torrent-engine/index.html")


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    site = Path(sys.argv[1]).resolve()
    problems = [f"there is no api/{one}" for one in ("index.html", *TYPES) if not (site / "api" / one).exists()]
    pages = links = 0
    for page in site.rglob("*.html"):
        pages += 1
        for link in re.findall(r'href="([^"]*)"', page.read_text()):
            link = unquote(unescape(link).split("#")[0].split("?")[0])
            if link.startswith(OWN):
                target = site / link.removeprefix(OWN)
            elif not link or re.match(r"[a-z]+:|/", link):
                continue
            else:
                target = page.parent / link
            links += 1
            if not (target / "index.html").exists() and not target.is_file():
                problems.append(f"{page.relative_to(site)}: nothing at {link}")
    print(f"{pages} pages, {links} links within the site")
    if problems:
        sys.exit("\n".join(problems[:50] + ([f"and {len(problems) - 50} more"] if len(problems) > 50 else [])))


if __name__ == "__main__":
    main()
