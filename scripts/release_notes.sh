#!/usr/bin/env bash
# The section of CHANGELOG.md for one version: what a release page says to the people who update.
#
#   scripts/release_notes.sh 0.42.3     prints it; fails when the version has none
#   scripts/release_notes.sh            the versionName in app/build.gradle
#
# release.yml puts it into the release and stops before building without it; verify.sh asks for it, so
# a version bump without a word to the users does not get past the pull request.
set -euo pipefail
cd "$(dirname "$0")/.."

version="${1:-$(sed -nE 's/^ *versionName "([^"]+)".*/\1/p' app/build.gradle | head -1)}"
section=$(awk -v want="## $version" '$0 == want {on = 1; next} /^## / {on = 0} on' CHANGELOG.md)
for line in "**Why update:** " "**Зачем обновляться:** "; do
  if ! grep -qF "$line" <<< "$section"; then
    echo "CHANGELOG.md: version $version has no \"${line% }\" line. Say in its section what a person gets from it." >&2
    exit 1
  fi
done
# Without the blank lines around it.
printf '%s\n' "$section" | sed -e '/./,$!d'
