#!/usr/bin/env bash
# Uploads the kestrel-mesa packages mesa/package.lock names (the current build and the compat build for older
# Flatpak runtimes) to the `mesa` release of the image repository, where every version's file stays (the `apt`
# release is replaced as a whole by tools/publish-apt.sh, which would break the download of older tags). Each file
# is taken from build/out or build/mesa-download and must have the lock's sha256. Creates the release when it is
# absent. Needs gh with write access.
#   tools/publish-mesa.sh [--repo OWNER/NAME]
set -euo pipefail
cd "$(dirname "$0")/.."
REPO=tuanpham-dev/kestrel-images
while [ $# -gt 0 ]; do case "$1" in --repo) REPO=$2; shift;; *) echo "unknown argument: $1" >&2; exit 2;; esac; shift; done
. mesa/package.lock
if ! gh release view mesa --repo "$REPO" >/dev/null 2>&1; then
  gh release create mesa --repo "$REPO" --title "Kestrel Mesa packages" \
    --notes "kestrel-mesa packages by version; the app's build downloads the ones mesa/package.lock names and checks their sha256."
fi
for spec in "$MESA_DEB $MESA_DEB_SHA256" "$MESA_COMPAT_DEB $MESA_COMPAT_DEB_SHA256"; do
  # shellcheck disable=SC2086
  set -- $spec
  name=$1 want=$2 f=
  for c in "build/out/$name" "build/mesa-download/$name"; do [ -f "$c" ] && { f=$c; break; }; done
  [ -n "$f" ] || { echo "missing $name in build/out or build/mesa-download" >&2; exit 1; }
  got=$(sha256sum "$f" | cut -d' ' -f1)
  [ "$got" = "$want" ] || { echo "$f does not match mesa/package.lock (got $got, want $want)" >&2; exit 1; }
  gh release upload mesa "$f" --repo "$REPO" --clobber
  echo "uploaded $name to $REPO release mesa"
done
