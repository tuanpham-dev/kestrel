#!/usr/bin/env bash
# Prepares build/guest-sysroot/root: the Debian 13 arm64 packages of guest/sysroot.lock unpacked (dpkg-deb -x), the
# headers and libraries tools/build-im.sh and tools/build-xim.sh build the input-method helpers with, so no device
# is needed. Each package is downloaded once into build/guest-sysroot/debs, from the first of its URLs that gives the lock's
# sha256.
# Exits at once when the root was made from the same lock (a stamp of the lock's hash).
set -euo pipefail
cd "$(dirname "$0")/.."
LOCK=guest/sysroot.lock
S=build/guest-sysroot
want=$(sha256sum "$LOCK" | cut -d' ' -f1)
[ -f "$S/.stamp" ] && [ "$(cat "$S/.stamp")" = "$want" ] && [ -d "$S/root" ] && exit 0

mkdir -p "$S/debs"
rm -rf "$S/root" "$S/.stamp"
mkdir -p "$S/root"
while read -r name version sha urls; do
  case "$name" in ''|'#'*) continue ;; esac
  first=${urls%% *}
  deb=$S/debs/${first##*/}
  if [ ! -f "$deb" ] || [ "$(sha256sum "$deb" | cut -d' ' -f1)" != "$sha" ]; then
    rm -f "$deb"; got=
    for url in $urls; do
      curl -fsSL --retry 3 --proto '=https' --proto-redir '=https' -o "$deb.part" "$url" || { echo "guest sysroot: $url failed" >&2; continue; }
      got=$(sha256sum "$deb.part" | cut -d' ' -f1)
      [ "$got" = "$sha" ] && { mv "$deb.part" "$deb"; break; }
      echo "guest sysroot: $url does not match $LOCK (got $got, want $sha)" >&2
    done
    rm -f "$deb.part"
    [ -f "$deb" ] || { echo "guest sysroot: no source gave $name $version with the sha256 of $LOCK" >&2; exit 1; }
  fi
  dpkg-deb -x "$deb" "$S/root"
done < "$LOCK"
echo "$want" > "$S/.stamp"
echo "guest sysroot prepared at $S/root"
