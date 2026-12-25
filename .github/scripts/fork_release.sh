#!/usr/bin/env bash
# Releases this fork's bundle as v<upstream version>-dpv.<n>, next to the upstream tags.
#
# The upstream version is the one in gradle.properties, which only changes when an upstream
# release is merged, so the fork never bumps it and merges stay free of version conflicts. Each
# release builds the bundle, points patches-bundle.json (what Morphe Manager reads from main) at
# it, commits that file, tags the commit and publishes a GitHub release with the .mpp.
#
# Usage: fork_release.sh <owner/repo>   (needs GH_TOKEN and a git identity)
set -euo pipefail

repo="$1"
suffix="dpv"
base=$(sed -n 's/^version *= *//p' gradle.properties | tr -d '[:space:]')
[ -n "$base" ] || { echo "No version in gradle.properties" >&2; exit 1; }

git fetch --quiet --tags origin
last=$(git tag --list "v$base-$suffix.*" --sort=-v:refname | head -1)
if [ -n "$last" ]; then
    n=$(( ${last##*.} + 1 ))
    since="$last"
else
    n=1
    since="v$base"
fi
version="$base-$suffix.$n"
tag="v$version"

# Nothing new since the last release (for example a re-run): leave it as it is.
if [ -n "$last" ] && [ -z "$(git log --no-merges --format=%H "$since..HEAD" -- patches extensions)" ]; then
    echo "No bundle changes since $last"
    exit 0
fi

./gradlew :patches:buildAndroid -Pversion="$version" --no-daemon -q
mpp="patches/build/libs/patches-$version.mpp"
[ -f "$mpp" ] || { echo "Missing $mpp" >&2; exit 1; }

range="$since..HEAD"
git rev-parse -q --verify "$since^{commit}" >/dev/null || range="HEAD"
changes=$(git log --no-merges --invert-grep --grep='\[skip ci\]' --format='- %s' "$range" -- patches extensions | head -100)
notes=$(printf '## %s (%s)\n\nBased on upstream v%s.\n\n### Changes\n%s\n' \
    "$version" "$(date -u +%F)" "$base" "${changes:-- Rebuilt from upstream v$base.}")

jq -n --arg created "$(date -u +%Y-%m-%dT%H:%M:%S)" --arg notes "$notes" --arg version "$version" \
    --arg url "https://github.com/$repo/releases/download/$tag/patches-$version.mpp" \
    '{created_at: $created, description: $notes, download_url: $url, signature_download_url: "", version: $version}' \
    > patches-bundle.json

git add patches-bundle.json
git commit --quiet -m "chore: Release $tag [skip ci]"
git tag "$tag"
git push --quiet origin HEAD:main "$tag"
gh release create "$tag" "$mpp" --repo "$repo" --title "$tag" --notes "$notes" --latest
echo "Released $tag"
