#!/usr/bin/env bash
# Builds Kestrel's Mesa bundle: the kestrel-mesa package's /opt/kestrel/mesa tree, which the app
# mounts read-only at /opt/kestrel/mesa in every system (the same way as the guest tools), so every distribution
# runs the app's Mesa whatever its image or packages hold. Beside the current tree it packs the compat build's
# tree under compat/ (mounted at /opt/kestrel/mesa/compat by the Flatpak launcher for older runtimes), and each
# tree gets a FLATPAK-NEEDS file (tools/flatpak-needs.py: the libraries/symbols/versions it needs from outside).
#
# Input: build/out/kestrel-mesa_<version>-k<revision>_arm64.deb and kestrel-mesa-compat_<version>-k<revision>_arm64.deb
# (mesa/build-in-root.sh, the version is mesa/version.sh's), or else the published packages mesa/package.lock names,
# downloaded into build/mesa-download. Either file must have the lock's sha256; KESTREL_MESA_LOCAL=1 accepts an own
# build in build/out that differs. The two trees' Mesa versions must match (same release and patch series).
# The Debian build serves every distribution: Fedora already runs it, and the Arch package
# differs only in its library folder (lib/, not lib/aarch64-linux-gnu) and its version text.
#   build/guest-mesa/                       the trees (opt/kestrel/mesa without the prefix), MANIFEST
#   app/src/main/assets/guest-mesa.tar.zst  reproducible tar, zstd
#   app/src/main/assets/guest-mesa.id       the first 16 hex digits of sha256(MANIFEST)
# MANIFEST: sha256 of every file, and of the target text of every symbolic link. Without the debs the asset
# already there is kept when build/guest-mesa/.deb-sha256 (three lines: current, compat, the fit files' generator)
# says it was packed from the locked packages and that generator (a lock bump, or a fix to the needs file,
# therefore repacks); otherwise the packages are downloaded.
set -euo pipefail
cd "$(dirname "$0")/.."
. mesa/version.sh
. mesa/package.lock
A=app/src/main/assets
DEB=build/out/kestrel-mesa_${MESA_VERSION}-k${KESTREL_REVISION}_arm64.deb
CDEB=build/out/$MESA_COMPAT_DEB
# the lock-named current package in build/out: the keep test below is about local copies of the locked
# packages; an own build at a newer revision than the lock (version.sh ahead, before the upload) is not one
# and must not force a repack unless KESTREL_MESA_LOCAL=1 asks for it
LDEB=build/out/$MESA_DEB
sha() { sha256sum "$1" | cut -d' ' -f1; }
# the sha256s of the packages and of the fit files' generator the asset was packed from: the asset
# is kept without the packages only when all three are current (a lock bump or a needs fix repacks)
PACKED=build/guest-mesa/.deb-sha256
# the FLATPAK-NEEDS files' generator (this script and the needs tool): a change to either must repack,
# or the asset ships an old fit list that no longer matches the trees
GEN=$(cat tools/flatpak-needs.py tools/build-guest-mesa.sh | sha256sum | cut -d' ' -f1)
# keep the packed asset when it was packed from both locked packages, no local build diverges from its lock,
# and no own build was asked for: a missing local package then needs no download
keep=1
[ -f "$LDEB" ] && [ -f "$CDEB" ] && keep=0
[ -f "$A/guest-mesa.tar.zst" ] && [ -f "$A/guest-mesa.id" ] || keep=0
[ "$(sed -n 1p "$PACKED" 2>/dev/null)" = "$MESA_DEB_SHA256" ] || keep=0
[ "$(sed -n 2p "$PACKED" 2>/dev/null)" = "$MESA_COMPAT_DEB_SHA256" ] || keep=0
[ "$(sed -n 3p "$PACKED" 2>/dev/null)" = "$GEN" ] || keep=0
[ "${KESTREL_MESA_LOCAL:-0}" = 1 ] && keep=0
if [ -f "$LDEB" ] && [ "$(sha "$LDEB")" != "$MESA_DEB_SHA256" ]; then keep=0; fi
if [ -f "$CDEB" ] && [ "$(sha "$CDEB")" != "$MESA_COMPAT_DEB_SHA256" ]; then keep=0; fi
if [ "$keep" = 1 ]; then
    echo "guest mesa: keeping the asset ($(cat "$A/guest-mesa.id")), packed from the locked packages"; exit 0
fi
# The lock still names the published packages until the owner upload updates
# it, so mesa/version.sh may be ahead of it. Without KESTREL_MESA_LOCAL=1 the
# lock decides what is packed (the sha-pinned published packages, the same
# asset every checkout builds), and the gap is only reported; a hard stop here
# would leave every checkout unbuildable between a revision bump and its upload.
# With LOCAL=1 the own build at version.sh's revision is packed instead (below).
if [ "$MESA_DEB" != "${DEB##*/}" ] && [ "${KESTREL_MESA_LOCAL:-0}" != 1 ]; then
    echo "guest mesa: warning: mesa/package.lock names $MESA_DEB but mesa/version.sh gives ${DEB##*/}; packing the locked packages (upload with tools/publish-mesa.sh and update the lock, or set KESTREL_MESA_LOCAL=1 to pack the own build)" >&2
fi
# find-or-download one pinned package: build/out first (checksum must match unless KESTREL_MESA_LOCAL=1),
# else build/mesa-download from the URLs. Echoes the resolved path; exits naming the package on mismatch.
resolve_pkg() {
    local name=$1 want=$2 urls=$3 f=build/out/$1
    if [ -f "$f" ]; then
        if [ "${KESTREL_MESA_LOCAL:-0}" != 1 ] && [ "$(sha "$f")" != "$want" ]; then
            echo "guest mesa: $f does not match mesa/package.lock (got $(sha "$f"), want $want); KESTREL_MESA_LOCAL=1 packs an own build" >&2
            exit 1
        fi
        echo "$f"; return
    fi
    # Under KESTREL_MESA_LOCAL=1 only build/out counts: never fall through to
    # downloading the lock-named (published) package under the own-build name.
    if [ "${KESTREL_MESA_LOCAL:-0}" = 1 ]; then
        echo "guest mesa: KESTREL_MESA_LOCAL=1 but $1 is not in build/out; build it with mesa/build-in-root.sh" >&2; exit 1
    fi
    f=build/mesa-download/$1
    mkdir -p build/mesa-download
    if [ ! -f "$f" ] || [ "$(sha "$f")" != "$want" ]; then
        rm -f "$f"
        got=
        for url in $urls; do
            curl -fsSL --retry 3 --proto '=https' --proto-redir '=https' -o "$f.part" "$url" || { echo "guest mesa: $url failed" >&2; continue; }
            got=$(sha "$f.part")
            [ "$got" = "$want" ] && { mv "$f.part" "$f"; break; }
        done
        rm -f "$f.part"
        if [ ! -f "$f" ]; then
            if [ -n "$got" ]; then
                echo "guest mesa: downloaded package $name does not match mesa/package.lock (got $got, want $want)" >&2
            else
                echo "guest mesa: $name could not be downloaded from $urls" >&2
            fi
            exit 1
        fi
        echo "guest mesa: downloaded $name" >&2
    fi
    echo "$f"
}
# Under KESTREL_MESA_LOCAL=1 resolve the own-build (version.sh-named) packages
# from build/out instead of the lock-named published ones (see the name-check
# waiver above); the checksum waiver for LOCAL is in resolve_pkg.
CUR_NAME=$MESA_DEB
CDEB_NAME=$MESA_COMPAT_DEB
if [ "${KESTREL_MESA_LOCAL:-0}" = 1 ]; then
    CUR_NAME=${DEB##*/}
    CDEB_NAME=kestrel-mesa-compat_${MESA_VERSION}-k${KESTREL_REVISION}_arm64.deb
fi
CUR=$(resolve_pkg "$CUR_NAME" "$MESA_DEB_SHA256" "$MESA_DEB_URLS")
CDEB_R=$(resolve_pkg "$CDEB_NAME" "$MESA_COMPAT_DEB_SHA256" "$MESA_COMPAT_DEB_URLS")
B=build/guest-mesa
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
rm -rf "$B"
dpkg-deb -x "$CUR" "$T/deb"
mkdir -p "$B"
cp -a "$T/deb/opt/kestrel/mesa/." "$B/"
dpkg-deb -x "$CDEB_R" "$T/cdeb"
mkdir -p "$B/compat"
cp -a "$T/cdeb/opt/kestrel/mesa/compat/." "$B/compat/"
if [ "$(cat "$B/compat/kestrel-mesa.version")" != "$(cat "$B/kestrel-mesa.version")" ]; then
    echo "guest mesa: compat Mesa version ($(cat "$B/compat/kestrel-mesa.version")) differs from the current tree's ($(cat "$B/kestrel-mesa.version")): the two packages must be the same Mesa release and patch series" >&2
    exit 1
fi
# the tree: nothing writable by others, one mode for every file, programs and libraries 755
find "$B" -type d -exec chmod 755 {} +
find "$B" -type f -exec chmod 644 {} +
find "$B" -type f \( -name '*.so' -o -name '*.so.*' \) -exec chmod 755 {} +
# fit-check inputs (before MANIFEST, so both files are hashed into it): each tree's needs from outside itself
python3 tools/flatpak-needs.py "$B" "$B/FLATPAK-NEEDS" compat
python3 tools/flatpak-needs.py "$B/compat" "$B/compat/FLATPAK-NEEDS"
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
printf '%s\n%s\n%s\n' "$(sha "$CUR")" "$(sha "$CDEB_R")" "$GEN" > "$PACKED"
echo "guest mesa $(cat "$B/kestrel-mesa.version") ($ID): $(du -h "$A/guest-mesa.tar.zst" | cut -f1), $(wc -l < "$B/MANIFEST") entries"
