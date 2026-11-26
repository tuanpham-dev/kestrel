#!/usr/bin/env bash
# Uploads the kestrel-mesa package mesa/package.lock names to the `mesa` release of the image repository, where
# every version's file stays (the `apt` release is replaced as a whole by tools/publish-apt.sh, which would break
# the download of older tags). The file is taken from build/out or build/mesa-download and must have the lock's
# sha256. Creates the release when it is absent. Needs gh with write access.
#   tools/publish-mesa.sh [--repo OWNER/NAME]
set -euo pipefail
cd "$(dirname "$0")/.."
REPO=tuanpham-dev/kestrel-images
while [ $# -gt 0 ]; do case "$1" in --repo) REPO=$2; shift;; *) echo "unknown argument: $1" >&2; exit 2;; esac; shift; done
. mesa/package.lock
f=
for c in "build/out/$MESA_DEB" "build/mesa-download/$MESA_DEB"; do [ -f "$c" ] && { f=$c; break; }; done
[ -n "$f" ] || { echo "missing $MESA_DEB in build/out or build/mesa-download" >&2; exit 1; }
got=$(sha256sum "$f" | cut -d' ' -f1)
[ "$got" = "$MESA_DEB_SHA256" ] || { echo "$f does not match mesa/package.lock (got $got, want $MESA_DEB_SHA256)" >&2; exit 1; }
if ! gh release view mesa --repo "$REPO" >/dev/null 2>&1; then
  gh release create mesa --repo "$REPO" --title "Kestrel Mesa packages" \
    --notes "kestrel-mesa packages by version; the app's build downloads the one mesa/package.lock names and checks its sha256."
fi
gh release upload mesa "$f" --repo "$REPO" --clobber
echo "uploaded $MESA_DEB to $REPO release mesa"
