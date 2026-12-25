#!/usr/bin/env python3
"""Adds a release entry to CHANGELOG.md and keeps every entry ordered by version, newest first.

Morphe Manager shows a source's history from CHANGELOG.md on main. Fork releases (3.11.0.1) sit right
above the upstream release they are built on (3.11.0); after an upstream merge the new upstream entry
may land below them, so the whole file is put back in order. An entry for the same version is replaced.

Usage: fork_changelog.py <entry.md> [CHANGELOG.md]
"""

import re
import sys
from pathlib import Path

HEADING = re.compile(r"^## (\S+) \(\d{4}-\d{2}-\d{2}\)", re.MULTILINE)


def version_key(version):
    return [int(part) if part.isdigit() else -1 for part in re.split(r"[.-]", version)]


def entries(text):
    starts = [m.start() for m in HEADING.finditer(text)]
    head = text[:starts[0]] if starts else text
    blocks = [text[a:b].strip() + "\n" for a, b in zip(starts, starts[1:] + [len(text)])]
    return head, {HEADING.match(block).group(1): block for block in blocks}


def main(argv):
    entry = Path(argv[1]).read_text(encoding="utf-8").strip() + "\n"
    changelog = Path(argv[2] if len(argv) > 2 else "CHANGELOG.md")
    head, blocks = entries(changelog.read_text(encoding="utf-8") if changelog.exists() else "")
    match = HEADING.match(entry)
    if not match:
        sys.exit(f"No '## <version> (<date>)' heading in {argv[1]}")
    blocks[match.group(1)] = entry
    ordered = sorted(blocks, key=version_key, reverse=True)
    changelog.write_text(head + "\n".join(blocks[v] for v in ordered), encoding="utf-8")


if __name__ == "__main__":
    main(sys.argv)
