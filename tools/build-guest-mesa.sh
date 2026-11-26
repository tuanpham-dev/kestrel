#!/usr/bin/env bash
# Builds Kestrel's Mesa bundle: the kestrel-mesa package's /opt/kestrel/mesa tree, which the app
# mounts read-only at /opt/kestrel/mesa in every system (the same way as the guest tools), so every distribution
# runs the app's Mesa whatever its image or packages hold.
#
# Input: build/out/kestrel-mesa_<version>-k<revision>_arm64.deb (mesa/build-in-root.sh; the version is
# mesa/version.sh's), or else the published package mesa/package.lock names, downloaded into build/mesa-download.
# Either file must have the lock's sha256; KESTREL_MESA_LOCAL=1 accepts an own build in build/out that differs.
# The Debian build serves every distribution: Fedora already runs it, and the Arch package
# differs only in its library folder (lib/, not lib/aarch64-linux-gnu) and its version text.
#   build/guest-mesa/                       the tree (opt/kestrel/mesa without the prefix), MANIFEST
#   app/src/main/assets/guest-mesa.tar.zst  reproducible tar, zstd
#   app/src/main/assets/guest-mesa.id       the first 16 hex digits of sha256(MANIFEST)
# MANIFEST: sha256 of every file, and of the target text of every symbolic link. Without the deb the asset
# already there is kept when build/guest-mesa/.deb-sha256 says it was packed from the locked package (a lock bump
# therefore repacks); otherwise the package is downloaded.
set -euo pipefail
cd "$(dirname "$0")/.."
. mesa/version.sh
. mesa/package.lock
A=app/src/main/assets
DEB=build/out/kestrel-mesa_${MESA_VERSION}-k${KESTREL_REVISION}_arm64.deb
sha() { sha256sum "$1" | cut -d' ' -f1; }
# the sha256 of the package the asset was packed from: the asset is kept without a package only when it is the lock's
PACKED=build/guest-mesa/.deb-sha256
if [ -f "$DEB" ]; then
    if [ "${KESTREL_MESA_LOCAL:-0}" != 1 ] && [ "$(sha "$DEB")" != "$MESA_DEB_SHA256" ]; then
        echo "guest mesa: $DEB does not match mesa/package.lock (got $(sha "$DEB"), want $MESA_DEB_SHA256); KESTREL_MESA_LOCAL=1 packs an own build" >&2
        exit 1
    fi
elif [ -f "$A/guest-mesa.tar.zst" ] && [ -f "$A/guest-mesa.id" ] && [ "$(cat "$PACKED" 2>/dev/null)" = "$MESA_DEB_SHA256" ]; then
    echo "guest mesa: $DEB missing, keeping the asset ($(cat "$A/guest-mesa.id")), packed from the locked package"; exit 0
else
    if [ "$MESA_DEB" != "${DEB##*/}" ]; then
        echo "guest mesa: mesa/package.lock names $MESA_DEB, mesa/version.sh gives ${DEB##*/}: build it with mesa/build-in-root.sh" >&2; exit 1
    fi
    D=build/mesa-download
    DEB=$D/$MESA_DEB
    mkdir -p "$D"
    if [ ! -f "$DEB" ] || [ "$(sha "$DEB")" != "$MESA_DEB_SHA256" ]; then
        rm -f "$DEB"
        got=
        for url in $MESA_DEB_URLS; do
            curl -fsSL --retry 3 --proto '=https' --proto-redir '=https' -o "$DEB.part" "$url" || { echo "guest mesa: $url failed" >&2; continue; }
            got=$(sha "$DEB.part")
            [ "$got" = "$MESA_DEB_SHA256" ] && { mv "$DEB.part" "$DEB"; break; }
        done
        rm -f "$DEB.part"
        if [ ! -f "$DEB" ]; then
            if [ -n "$got" ]; then
                echo "guest mesa: downloaded package does not match mesa/package.lock (got $got, want $MESA_DEB_SHA256)" >&2
            else
                echo "guest mesa: $MESA_DEB could not be downloaded from $MESA_DEB_URLS" >&2
            fi
            exit 1
        fi
        echo "guest mesa: downloaded $MESA_DEB"
    fi
fi
B=build/guest-mesa
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
rm -rf "$B"
dpkg-deb -x "$DEB" "$T/deb"
mkdir -p "$B"
cp -a "$T/deb/opt/kestrel/mesa/." "$B/"
# the tree: nothing writable by others, one mode for every file, programs and libraries 755
find "$B" -type d -exec chmod 755 {} +
find "$B" -type f -exec chmod 644 {} +
find "$B" -type f \( -name '*.so' -o -name '*.so.*' \) -exec chmod 755 {} +
(cd "$B" && find . \( -type f -o -type l \) ! -name MANIFEST | LC_ALL=C sort | while IFS= read -r f; do
    if [ -L "$f" ]; then printf '%s  %s\n' "$(printf %s "$(readlink "$f")" | sha256sum | cut -d' ' -f1)" "$f"
    else printf '%s  %s\n' "$(sha256sum < "$f" | cut -d' ' -f1)" "$f"; fi
done > MANIFEST)
chmod 644 "$B/MANIFEST"
ID=$(sha256sum "$B/MANIFEST" | cut -c1-16)
mkdir -p "$A"
tar -C "$B" --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -cf - . | zstd -q -19 -T0 -o "$T/guest-mesa.tar.zst"
echo "$ID" > "$T/guest-mesa.id"
for f in guest-mesa.tar.zst guest-mesa.id; do cmp -s "$T/$f" "$A/$f" || cp "$T/$f" "$A/$f"; done
sha "$DEB" > "$PACKED"
echo "guest mesa $(cat "$B/kestrel-mesa.version") ($ID): $(du -h "$A/guest-mesa.tar.zst" | cut -f1), $(wc -l < "$B/MANIFEST") entries"
