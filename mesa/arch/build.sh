#!/usr/bin/env bash
# Builds kestrel-mesa as an Arch Linux ARM package (mesa/arch/PKGBUILD) in an aarch64 chroot
# through qemu-user, in an unprivileged user namespace. The builder root is a copy of the Arch
# image's base (rootfs/build-arch.sh makes it) with the build tools added; nothing of it goes
# into an image. Output: build/out/kestrel-mesa-<version>-1-aarch64.pkg.tar.xz
#   mesa/arch/build.sh [IMAGE_WORK_DIR]   (default: the newest build/rootfs-archlinuxarm-*)
set -euo pipefail
umask 022
REPO=$(cd "$(dirname "$0")/../.." && pwd)
cd "$REPO"
export PATH="$PATH:/usr/sbin:/sbin"
. mesa/version.sh
BASE=${1:-$(ls -d build/rootfs-archlinuxarm-* 2>/dev/null | sort | tail -1)}
[ -f "$BASE/.base-done" ] || { echo "no Arch base: run rootfs/build-arch.sh first" >&2; exit 1; }
ROOT=build/arch-mesa-root
TARBALL=build/mesa-work/mesa-$MESA_VERSION.tar.xz
if [ ! -f "$TARBALL" ]; then
    mkdir -p build/mesa-work
    curl -fL --retry 3 -o "$TARBALL.part" "https://archive.mesa3d.org/mesa-$MESA_VERSION.tar.xz"
    mv "$TARBALL.part" "$TARBALL"
fi
echo "$MESA_SHA256  $TARBALL" | sha256sum -c --quiet -

# the package's build directory: PKGBUILD with the version, the patches and their checksums
PKG=build/arch-mesa-pkg
[ -d "$PKG" ] && unshare --map-auto --map-root-user rm -rf "$PKG"
mkdir -p "$PKG"
cp "$TARBALL" "$PKG/"
names=(); sums=()
for p in mesa/patches/*.patch; do cp "$p" "$PKG/"; names+=("'$(basename "$p")'"); sums+=("'$(sha256sum "$p" | cut -d' ' -f1)'"); done
sed -e "s/@MESA_VERSION@/$MESA_VERSION/; s/@KESTREL_REVISION@/$KESTREL_REVISION/; s/@MESA_SHA256@/$MESA_SHA256/" \
    -e "s/@PATCHES@/${names[*]}/; s/@PATCH_SUMS@/${sums[*]}/" mesa/arch/PKGBUILD > "$PKG/PKGBUILD"

if [ ! -f "$ROOT/.ready" ]; then
    [ -d "$ROOT" ] && unshare --map-auto --map-root-user rm -rf "$ROOT"
    mkdir -p "$ROOT"
    unshare --map-auto --map-root-user cp -a "$BASE/root/." "$ROOT/"
fi
mkdir -p build/out
unshare --map-auto --map-root-user --mount --pid --fork bash -euo pipefail -c '
R=$1; PKG=$2; OUT=$3
mount -t proc proc "$R/proc"; mount --rbind /dev "$R/dev"; mount -t tmpfs tmpfs "$R/tmp"; mount -t tmpfs tmpfs "$R/run"
mkdir -p "$R/build" "$R/out"; mount --bind "$PKG" "$R/build"; mount --bind "$OUT" "$R/out"
rm -f "$R/etc/resolv.conf"; cp /etc/resolv.conf "$R/etc/resolv.conf"
grep -q "^DisableSandbox" "$R/etc/pacman.conf" || sed -i "/^\[options\]/a DisableSandbox" "$R/etc/pacman.conf"
sed -i "s/^CheckSpace/#CheckSpace/" "$R/etc/pacman.conf"
ch() { chroot "$R" /usr/bin/env -i PATH=/usr/bin:/usr/sbin HOME=/root LANG=C.UTF-8 "$@"; }
. <(grep -E "^(makedepends|depends)=" "$PKG/PKGBUILD")
if [ ! -f "$R/.ready" ]; then
  [ -d "$R/etc/pacman.d/gnupg" ] || { ch pacman-key --init; ch pacman-key --populate archlinuxarm; }
  ch pacman -Syu --noconfirm --needed base-devel "${depends[@]}" "${makedepends[@]}"
  ch getent passwd builder >/dev/null || ch useradd -m -u 2000 builder
  touch "$R/.ready"
else
  # a cached builder still gets what a changed PKGBUILD asks for (makepkg runs with --nodeps)
  ch pacman -Syu --noconfirm --needed base-devel "${depends[@]}" "${makedepends[@]}"
fi
chown -R 2000:2000 "$R/build"
ch su builder -c "cd /build && makepkg --nodeps --noconfirm -f"
cp "$R"/build/kestrel-mesa-*.pkg.tar.* "$R/out/"
' _ "$ROOT" "$REPO/$PKG" "$REPO/build/out"
ls -la build/out/kestrel-mesa-*.pkg.tar.*
