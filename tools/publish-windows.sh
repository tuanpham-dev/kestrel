#!/usr/bin/env bash
# Uploads the Windows apps bundle windows/package.lock names to the `windows` release of the image repository, where every
# version's file stays (the catalog entry names one file by its sha256; an older catalog still names the older file). The file is
# taken from build/windows or build/out and must have the lock's sha256 and size; both are checked before anything is sent.
# Creates the release when it is absent. A file of that name already in the release is never replaced: the same digest is
# "already uploaded", another one is refused (a published bundle's sha256 is in catalogs people have). Needs gh with write access.
#   tools/publish-windows.sh [--repo OWNER/NAME] [--file FILE]
set -euo pipefail
cd "$(dirname "$0")/.."
REPO=tuanpham-dev/kestrel-images
f=
while [ $# -gt 0 ]; do
  case "$1" in
    --repo) [ $# -ge 2 ] || { echo "--repo needs OWNER/NAME" >&2; exit 2; }; REPO=$2; shift ;;
    --file) [ $# -ge 2 ] || { echo "--file needs a file" >&2; exit 2; }; f=$2; shift ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done
# (the lock is plain assignments: read, never run)
lock() { sed -n "s/^$1=//p" windows/package.lock | head -n 1; }
[ -f windows/package.lock ] || { echo "windows/package.lock is missing" >&2; exit 1; }
name=$(lock WINDOWS_BUNDLE) want_sha=$(lock WINDOWS_BUNDLE_SHA256) want_size=$(lock WINDOWS_BUNDLE_SIZE)
[ -n "$name" ] && [ -n "$want_sha" ] && [ -n "$want_size" ] || { echo "windows/package.lock lacks WINDOWS_BUNDLE, its sha256 or its size" >&2; exit 1; }
if [ -z "$f" ]; then
  for c in "build/windows/$name" "build/out/$name"; do [ -f "$c" ] && { f=$c; break; }; done
  [ -n "$f" ] || { echo "missing $name in build/windows or build/out" >&2; exit 1; }
fi
[ -f "$f" ] || { echo "no file $f" >&2; exit 1; }
[ "$(basename "$f")" = "$name" ] || { echo "$f is not named $name (windows/package.lock)" >&2; exit 1; }
got_size=$(stat -L -c %s "$f")
[ "$got_size" = "$want_size" ] || { echo "$f does not match windows/package.lock (size $got_size, want $want_size)" >&2; exit 1; }
got=$(sha256sum "$f" | cut -d' ' -f1)
[ "$got" = "$want_sha" ] || { echo "$f does not match windows/package.lock (got $got, want $want_sha)" >&2; exit 1; }
if ! gh release view windows --repo "$REPO" >/dev/null 2>&1; then
  gh release create windows --repo "$REPO" --title "Kestrel Windows apps bundles" \
    --notes "kestrel-windows bundles by version; Kestrel's app catalog names one file and its sha256, and the installer checks it."
else
  # "NAME<TAB>DIGEST" of every asset (the digest is "sha256:HEX"; empty where GitHub gives none)
  assets=$(gh release view windows --repo "$REPO" --json assets --jq '.assets[] | [.name, (.digest // "")] | @tsv') \
    || { echo "the assets of the windows release could not be read" >&2; exit 1; }
  have=$(printf '%s\n' "$assets" | awk -F '\t' -v n="$name" '$1 == n { print ($2 == "" ? "none" : $2); exit }')
  if [ "$have" = "sha256:$want_sha" ]; then echo "$name is in $REPO release windows already (same sha256)"; exit 0; fi
  if [ -n "$have" ]; then
    echo "$REPO release windows has another $name (digest $have, want sha256:$want_sha): not replaced; raise the revision" >&2
    exit 1
  fi
fi
gh release upload windows "$f" --repo "$REPO"
echo "uploaded $name to $REPO release windows"
