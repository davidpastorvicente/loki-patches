#!/usr/bin/env bash
# Releases this fork's bundle as v<upstream version>.<n> (v3.11.0.1, v3.11.0.2, ...).
#
# Four numbers, not a -suffix: Morphe Manager treats any version with a '-' as a pre-release of the
# version before it (3.11.0-x < 3.11.0) and leaves it out of a source's history. The upstream version
# is the one in gradle.properties, which only changes when an upstream release is merged, so the fork
# never bumps it and merges stay free of version conflicts.
#
# Each release builds the bundle, adds its notes to CHANGELOG.md (the history Morphe Manager shows),
# points patches-bundle.json (what Morphe Manager installs from) at it, commits both, tags the commit
# and publishes a GitHub release with the .mpp.
#
# Usage: fork_release.sh <owner/repo>   (needs GH_TOKEN and a git identity)
set -euo pipefail

repo="$1"
base=$(sed -n 's/^version *= *//p' gradle.properties | tr -d '[:space:]')
[ -n "$base" ] || { echo "No version in gradle.properties" >&2; exit 1; }

git fetch --quiet --tags origin
last=$(git tag --list "v$base.*" --sort=-v:refname | grep -E "^v$base\.[0-9]+$" | head -1 || true)
n=1
[ -n "$last" ] && n=$(( ${last##*.} + 1 ))
version="$base.$n"
tag="v$version"
# The notes start at the newest fork release, which may be on an older upstream version.
since=$(git tag --list --sort=-v:refname --merged HEAD | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$' | head -1 || true)
[ -n "$since" ] || since="v$base"

# Nothing new since the last release (for example a re-run): leave it as it is.
if [ -n "$last" ] && [ -z "$(git log --format=%H "$last..HEAD" -- patches extensions)" ]; then
    echo "No bundle changes since $last"
    exit 0
fi

# Builds the bundle and writes patches-list.json, which the notes count patches from (not committed).
# buildAndroid then adds classes.dex, without which Morphe Manager on Android cannot load any patch.
rm -f patches/build/libs/*.mpp
./gradlew generatePatchesList -Pversion="$version" -PbundleVersion="$version" --no-daemon -q
./gradlew :patches:buildAndroid -Pversion="$version" --no-daemon -q
mpp="patches/build/libs/patches-$version.mpp"
[ -f "$mpp" ] || { echo "Missing $mpp" >&2; exit 1; }
unzip -l "$mpp" | grep -q ' classes\.dex$' || { echo "$mpp has no classes.dex" >&2; exit 1; }

# Same format as upstream's releases; commit subjects follow upstream's feat(app): / fix(app): form.
notes=$(python3 .github/scripts/fork_release_notes.py "$repo" "$version" "$since")
notes_file=$(mktemp)
printf '%s\n' "$notes" > "$notes_file"
python3 .github/scripts/fork_changelog.py "$notes_file" CHANGELOG.md

jq -n --arg created "$(date -u +%Y-%m-%dT%H:%M:%S)" --arg notes "$notes" --arg version "$version" \
    --arg url "https://github.com/$repo/releases/download/$tag/patches-$version.mpp" \
    '{created_at: $created, description: $notes, download_url: $url, signature_download_url: "", version: $version}' \
    > patches-bundle.json

git add patches-bundle.json CHANGELOG.md
git commit --quiet -m "chore: Release $tag [skip ci]"
git tag -a "$tag" -m "$tag"
git push --quiet origin HEAD:main "$tag"
gh release create "$tag" "$mpp" --repo "$repo" --title "$tag" --notes-file "$notes_file" --latest
echo "Released $tag"
