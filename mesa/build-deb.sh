#!/bin/sh
# Builds the Kestrel Mesa package: Turnip (Vulkan on Adreno through KGSL), Zink (OpenGL on
# Vulkan) and GBM, installed under /opt/kestrel/mesa so it never replaces the distro's Mesa
# (llvmpipe stays the software fallback). Applies every patch in mesa/patches/ in order.
#
# Runs inside an arm64 Debian 13 root (see mesa/build-in-root.sh):
#   mesa/build-deb.sh <work dir> <output dir>
# Output: kestrel-mesa_<version>-k<revision>_arm64.deb
set -eu

HERE=$(cd "$(dirname "$0")" && pwd)
. "$HERE/version.sh"
WORK=$(mkdir -p "$1" && cd "$1" && pwd)
OUT=$(mkdir -p "$2" && cd "$2" && pwd)
PREFIX=/opt/kestrel/mesa
LIBDIR=lib/aarch64-linux-gnu
SRC=$WORK/mesa-$MESA_VERSION
TARBALL=$WORK/mesa-$MESA_VERSION.tar.xz
PKGVER=$MESA_VERSION-k$KESTREL_REVISION

if [ ! -f "$TARBALL" ]; then
    curl -fL --retry 3 -o "$TARBALL.part" "https://archive.mesa3d.org/mesa-$MESA_VERSION.tar.xz"
    mv "$TARBALL.part" "$TARBALL"
fi
echo "$MESA_SHA256  $TARBALL" | sha256sum -c -

rm -rf "$SRC"
tar -xJf "$TARBALL" -C "$WORK"
for p in "$HERE"/patches/*.patch; do
    [ -e "$p" ] || continue
    echo "applying $(basename "$p")"
    patch -d "$SRC" -p1 --fuzz=0 --no-backup-if-mismatch < "$p"
done

# Turnip with both kernel backends (KGSL is picked at run time when there is no msm DRM device;
# the msm backend keeps the WSI's DRM image path). OpenGL only through Zink, no LLVM.
meson setup "$SRC/build" "$SRC" \
    --prefix="$PREFIX" --libdir="$LIBDIR" \
    --buildtype=release -Db_ndebug=true -Dstrip=true --wrap-mode=nofallback \
    -Dplatforms=x11,wayland \
    -Dvulkan-drivers=freedreno -Dfreedreno-kmds=msm,kgsl \
    -Dgallium-drivers=zink \
    -Dopengl=true -Dglx=dri -Degl=enabled -Dgles1=disabled -Dgles2=enabled \
    -Dglvnd=enabled -Dglvnd-vendor-name=kestrel \
    -Dgbm=enabled -Dllvm=disabled -Dvalgrind=disabled -Dlibunwind=disabled \
    -Dvideo-codecs= -Dtools= -Dvulkan-layers= -Dbuild-tests=false
ninja -C "$SRC/build"

STAGE=$WORK/stage
rm -rf "$STAGE"
DESTDIR=$STAGE meson install -C "$SRC/build" --no-rebuild --quiet
rm -rf "$STAGE$PREFIX/include" "$STAGE$PREFIX/$LIBDIR/pkgconfig"
echo "$PKGVER" > "$STAGE$PREFIX/kestrel-mesa.version"

# Make the loaders find this build without touching the distro's files:
# Vulkan ICD manifest, glvnd EGL vendor file, and a linker path for libgbm/libglapi.
ICD=$(ls "$STAGE$PREFIX"/share/vulkan/icd.d/freedreno_icd.*.json)
mkdir -p "$STAGE/usr/share/vulkan/icd.d" "$STAGE/usr/share/glvnd/egl_vendor.d" "$STAGE/etc/ld.so.conf.d"
sed "s#\"library_path\": \"[^\"]*\"#\"library_path\": \"$PREFIX/$LIBDIR/libvulkan_freedreno.so\"#" \
    "$ICD" > "$STAGE/usr/share/vulkan/icd.d/kestrel_icd.aarch64.json"
for f in "$STAGE$PREFIX"/share/glvnd/egl_vendor.d/*.json; do
    [ -e "$f" ] || continue
    sed "s#\"library_path\" *: *\"[^\"]*\"#\"library_path\" : \"$PREFIX/$LIBDIR/libEGL_kestrel.so.0\"#" \
        "$f" > "$STAGE/usr/share/glvnd/egl_vendor.d/10_kestrel.json"
done
# No ld.so.conf entry: the session puts $PREFIX/$LIBDIR on LD_LIBRARY_PATH and sets VK_DRIVER_FILES
# (a global entry made Debian's own Vulkan manifest load this driver a second time).
rmdir "$STAGE/etc/ld.so.conf.d" "$STAGE/etc" 2>/dev/null || true

mkdir -p "$STAGE/DEBIAN"
cat > "$STAGE/DEBIAN/control" <<EOF
Package: kestrel-mesa
Version: $PKGVER
Architecture: arm64
Maintainer: Kestrel <kestrel@localhost>
Depends: libc6, libdrm2, libexpat1, zlib1g, libzstd1, libelf1t64, libglvnd0, libegl1, libgl1, libgles2, libx11-6, libx11-xcb1, libxcb1, libxcb-dri3-0, libxcb-present0, libxcb-randr0, libxcb-shm0, libxcb-sync1, libxcb-xfixes0, libxshmfence1, libwayland-client0, libwayland-server0, libvulkan1
Section: graphics
Priority: optional
Description: Mesa for Kestrel: Turnip on KGSL, Zink and GBM
 Installed under $PREFIX beside the distribution's Mesa.
EOF
dpkg-deb --root-owner-group --build "$STAGE" "$OUT/kestrel-mesa_${PKGVER}_arm64.deb"
echo "built $OUT/kestrel-mesa_${PKGVER}_arm64.deb"
