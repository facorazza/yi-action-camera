#!/usr/bin/env python3
"""Check documentation links and the generated GitHub Pages output.

Without arguments, verifies that every relative Markdown link and image in the
published documents resolves in the repository. With --site DIR, verifies the
Jekyll output contains the rendered pages and the screenshots they reference.

Standard library only; runs the same way on a laptop and in CI.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path
from urllib.parse import unquote

# The documents that make up the Pages site (see _config.yml).
DOCUMENTS = ["README.md", "PLAN.md", "AGENTS.md", "docs/protocol.md", "docs/release.md"]

# Rendered pages that must exist after a Jekyll build.
REQUIRED_PAGES = ["index.html", "PLAN.html", "AGENTS.html", "docs/protocol.html"]

LINK_RE = re.compile(r"!?\[[^\]]*\]\(\s*<?([^)\s>]+)>?(?:\s+[\"'][^)]*[\"'])?\s*\)")
FENCE_RE = re.compile(r"^\s*(```|~~~)")
SCHEME_RE = re.compile(r"^[a-zA-Z][a-zA-Z0-9+.-]*:")
INLINE_CODE_RE = re.compile(r"`+[^`]*`+")


def markdown_links(text: str) -> list[tuple[str, bool]]:
    """Return (target, is_image) for links outside fenced and inline code."""
    links: list[tuple[str, bool]] = []
    in_fence = False
    for line in text.splitlines():
        if FENCE_RE.match(line):
            in_fence = not in_fence
            continue
        if in_fence:
            continue
        line = INLINE_CODE_RE.sub("", line)
        for match in LINK_RE.finditer(line):
            marker = match.group(0)
            target = match.group(1)
            links.append((target, marker.lstrip().startswith("!")))
    return links


def check_sources(root: Path) -> int:
    errors: list[str] = []
    checked = 0
    for document in DOCUMENTS:
        path = root / document
        if not path.is_file():
            errors.append(f"{document}: missing document")
            continue
        text = path.read_text(encoding="utf-8")
        for target, _ in markdown_links(text):
            if SCHEME_RE.match(target) or target.startswith(("#", "/")):
                continue
            relative = unquote(target.split("#", 1)[0].split("?", 1)[0])
            if not relative:
                continue
            resolved = (path.parent / relative).resolve()
            checked += 1
            if not resolved.exists():
                errors.append(f"{document}: {target} does not exist")
            elif resolved != root and root not in resolved.parents:
                errors.append(f"{document}: {target} escapes the repository")
    for error in errors:
        print(error, file=sys.stderr)
    if errors:
        return 1
    print(f"checked {checked} relative links in {len(DOCUMENTS)} documents")
    return 0


def check_site(root: Path, site: Path) -> int:
    errors: list[str] = []
    for page in REQUIRED_PAGES:
        if not (site / page).is_file():
            errors.append(f"site: {page} was not generated")
    index = site / "index.html"
    index_text = index.read_text(encoding="utf-8") if index.is_file() else ""
    readme = root / "README.md"
    images = [t for t, is_image in markdown_links(readme.read_text(encoding="utf-8")) if is_image]
    for image in images:
        relative = unquote(image.split("#", 1)[0].split("?", 1)[0])
        if not (site / relative).is_file():
            errors.append(f"site: image {relative} is missing")
        if Path(relative).name not in index_text:
            errors.append(f"site: index.html does not render {relative}")
    for error in errors:
        print(error, file=sys.stderr)
    if errors:
        return 1
    print(f"checked {len(REQUIRED_PAGES)} pages and {len(images)} screenshots in {site}")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--site", metavar="DIR", help="check a built Jekyll site")
    parser.add_argument(
        "--root",
        default=Path(__file__).resolve().parent.parent,
        type=Path,
        help="repository root (default: the parent of scripts/)",
    )
    args = parser.parse_args()
    root = args.root.resolve()
    if args.site:
        return check_site(root, Path(args.site).resolve())
    return check_sources(root)


if __name__ == "__main__":
    raise SystemExit(main())
