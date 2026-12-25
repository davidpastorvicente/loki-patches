#!/usr/bin/env python3
"""Release notes of a fork release, in the same format as upstream's release_notes.py.

Only the fork's own commits count: upstream commits (reachable from upstream release tags) are left
out, and each upstream release merged since the last fork release becomes an "Includes upstream" line.
Commit subjects use the same conventional form as upstream (feat(google photos): ...).

Upstream releases have three numbers (v3.11.0), fork releases four (v3.11.0.1).

Usage: fork_release_notes.py <owner/repo> <version> <since tag>
"""

import re
import subprocess
import sys

import release_notes


def git(*args):
    return subprocess.run(["git", *args], capture_output=True, text=True, check=True).stdout


def main(argv):
    slug, version, since = argv[1:4]
    upstream = [t for t in git("tag", "--list", "--merged", "HEAD").split() if re.fullmatch(r"v\d+\.\d+\.\d+", t)]
    merged = sorted((t for t in upstream if t in git("tag", "--merged", "HEAD", "--no-merged", since).split()),
                    key=lambda t: [int(x) for x in t[1:].split(".")])

    extra = [(f"feat: Includes upstream Loki Patches {tag[1:]}", "") for tag in merged]

    def commits(_last_tag):
        yield from extra
        out = git("log", "--no-merges", "--format=%s%x1f%b%x1e", f"{since}..HEAD", "--not", *upstream)
        for record in out.split("\x1e"):
            if record.strip():
                subject, _, body = record.strip().partition("\x1f")
                yield subject.strip(), body

    release_notes.commits = commits
    release_notes.main(["release_notes.py", slug, version, since])


if __name__ == "__main__":
    main(sys.argv)
