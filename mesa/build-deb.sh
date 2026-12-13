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
# KESTREL_MESA_FLAVOR=compat builds the same Mesa/patches against the jammy builder root's
# glibc 2.35 baseline, installed under /opt/kestrel/mesa/compat as kestrel-mesa-compat (for
# Flatpak runtimes 22.08/23.08; see tools/make-builder.sh --compat and build-in-root.sh).
FLAVOR=${KESTREL_MESA_FLAVOR:-current}
if [ "$FLAVOR" = compat ]; then
    PREFIX=/opt/kestrel/mesa/compat
    PKGNAME=kestrel-mesa-compat
else
    PREFIX=/opt/kestrel/mesa
    PKGNAME=kestrel-mesa
fi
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

if [ "$FLAVOR" = compat ]; then
    # jammy's toolchain is too old for Mesa 26.2.7 in three places; supply the missing pieces
    # from pinned tarballs:
    #   - meson 1.7.0 sdist, for jammy's 0.61 < Mesa's >= 1.4.0 (installed --no-build-isolation
    #     from the pinned local file: no PyPI fetch, jammy's setuptools builds it)
    #   - wayland-protocols 1.44 (jammy's 1.25 < Mesa's >= 1.41; headers/XML only)
    #   - glslang 15.2.0 (jammy's 11.8.0 < Mesa's >= 12.2 for Turnip BVH)
    #   - clang-14 as the compiler: gcc 11's libstdc++ cannot compile tu_autotune.h and
    #     gcc 12 rejects tu_rmv.cc's anonymous-union designated initializers; clang uses
    #     jammy's libstdc++ (GLIBCXX <= 3.4.30), keeping the 22.08 ceiling.
    export CC=clang-14 CXX=clang++-14
    export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
    export PKG_CONFIG_PATH=/usr/local/lib/aarch64-linux-gnu/pkgconfig:/usr/local/lib/pkgconfig:/usr/local/share/pkgconfig
    MS=$WORK/meson-1.7.0.tar.gz
    if [ ! -f "$MS" ]; then
        curl -fL --retry 3 -o "$MS.part" "https://github.com/mesonbuild/meson/releases/download/1.7.0/meson-1.7.0.tar.gz"
        mv "$MS.part" "$MS"
    fi
    echo "08efbe84803eed07f863b05092d653a9d348f7038761d900412fddf56deb0284  $MS" | sha256sum -c -
    pip3 install --no-deps --no-build-isolation "$MS"
    meson --version
    WP=$WORK/wayland-protocols-1.44.tar.xz
    if [ ! -f "$WP" ]; then
        curl -fL --retry 3 -o "$WP.part" "https://gitlab.freedesktop.org/wayland/wayland-protocols/-/releases/1.44/downloads/wayland-protocols-1.44.tar.xz"
        mv "$WP.part" "$WP"
    fi
    echo "3df1107ecf8bfd6ee878aeca5d3b7afd81248a48031e14caf6ae01f14eebb50e  $WP" | sha256sum -c -
    rm -rf "$WORK/wayland-protocols-1.44"
    tar -xJf "$WP" -C "$WORK"
    meson setup "$WORK/wayland-protocols-1.44/build" "$WORK/wayland-protocols-1.44" \
        --prefix=/usr/local -Dtests=false
    ninja -C "$WORK/wayland-protocols-1.44/build"
    meson install -C "$WORK/wayland-protocols-1.44/build" --no-rebuild --quiet
    GL=$WORK/glslang-15.2.0.tar.gz
    if [ ! -f "$GL" ]; then
        curl -fL --retry 3 -o "$GL.part" "https://github.com/KhronosGroup/glslang/archive/refs/tags/15.2.0.tar.gz"
        mv "$GL.part" "$GL"
    fi
    echo "45e3920d264d5c2cc3bfaec0e5dbb66cffd549255e0aaaf38cd283918e35c8ba  $GL" | sha256sum -c -
    rm -rf "$WORK/glslang-15.2.0"
    tar -xzf "$GL" -C "$WORK"
    cmake -S "$WORK/glslang-15.2.0" -B "$WORK/glslang-15.2.0/build" \
        -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=/usr/local \
        -DENABLE_OPT=OFF -DBUILD_SHARED_LIBS=OFF -DGLSLANG_TESTS=OFF
    cmake --build "$WORK/glslang-15.2.0/build" -j"$(nproc)"
    cmake --install "$WORK/glslang-15.2.0/build"
fi

# Turnip with both kernel backends (KGSL is picked at run time when there is no msm DRM device;
# the msm backend keeps the WSI's DRM image path). OpenGL only through Zink, no LLVM.
meson setup "$SRC/build" "$SRC" \
    --prefix="$PREFIX" --libdir="$LIBDIR" \
    --buildtype=release -Db_ndebug=true -Dstrip=true --wrap-mode=nofallback \
    -Dplatforms=x11,wayland \
    -Dvulkan-drivers=freedreno,virtio -Dfreedreno-kmds=msm,kgsl \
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
if [ "$FLAVOR" = compat ]; then
    # Compat ships no /usr files: the ICD and glvnd vendor files stay in the tree with their
    # absolute compat library paths (the launcher points loaders at them explicitly).
    ICD=$(ls "$STAGE$PREFIX"/share/vulkan/icd.d/freedreno_icd.*.json)
    sed "s#\"library_path\": \"[^\"]*\"#\"library_path\": \"$PREFIX/$LIBDIR/libvulkan_freedreno.so\"#" \
        "$ICD" > "$ICD.new"
    mv "$ICD.new" "$ICD"
    ICD=$(ls "$STAGE$PREFIX"/share/vulkan/icd.d/virtio_icd.*.json)
    sed "s#\"library_path\": \"[^\"]*\"#\"library_path\": \"$PREFIX/$LIBDIR/libvulkan_virtio.so\"#" \
        "$ICD" > "$ICD.new"
    mv "$ICD.new" "$ICD"
    for f in "$STAGE$PREFIX"/share/glvnd/egl_vendor.d/*.json; do
        [ -e "$f" ] || continue
        sed "s#\"library_path\" *: *\"[^\"]*\"#\"library_path\" : \"$PREFIX/$LIBDIR/libEGL_kestrel.so.0\"#" \
            "$f" > "$f.new"
        mv "$f.new" "$f"
    done
    DEPENDS=libc6
else
    ICD=$(ls "$STAGE$PREFIX"/share/vulkan/icd.d/freedreno_icd.*.json)
    mkdir -p "$STAGE/usr/share/vulkan/icd.d" "$STAGE/usr/share/glvnd/egl_vendor.d" "$STAGE/etc/ld.so.conf.d"
    sed "s#\"library_path\": \"[^\"]*\"#\"library_path\": \"$PREFIX/$LIBDIR/libvulkan_freedreno.so\"#" \
        "$ICD" > "$STAGE/usr/share/vulkan/icd.d/kestrel_icd.aarch64.json"
    ICD=$(ls "$STAGE$PREFIX"/share/vulkan/icd.d/virtio_icd.*.json)
    sed "s#\"library_path\": \"[^\"]*\"#\"library_path\": \"$PREFIX/$LIBDIR/libvulkan_virtio.so\"#" \
        "$ICD" > "$STAGE/usr/share/vulkan/icd.d/kestrel_virtio_icd.aarch64.json"
    for f in "$STAGE$PREFIX"/share/glvnd/egl_vendor.d/*.json; do
        [ -e "$f" ] || continue
        sed "s#\"library_path\" *: *\"[^\"]*\"#\"library_path\" : \"$PREFIX/$LIBDIR/libEGL_kestrel.so.0\"#" \
            "$f" > "$STAGE/usr/share/glvnd/egl_vendor.d/10_kestrel.json"
    done
    # No ld.so.conf entry: the session puts $PREFIX/$LIBDIR on LD_LIBRARY_PATH and sets VK_DRIVER_FILES
    # (a global entry made Debian's own Vulkan manifest load this driver a second time).
    rmdir "$STAGE/etc/ld.so.conf.d" "$STAGE/etc" 2>/dev/null || true
    DEPENDS="libc6, libdrm2, libexpat1, zlib1g, libzstd1, libelf1t64, libglvnd0, libegl1, libgl1, libgles2, libx11-6, libx11-xcb1, libxcb1, libxcb-dri3-0, libxcb-present0, libxcb-randr0, libxcb-shm0, libxcb-sync1, libxcb-xfixes0, libxshmfence1, libwayland-client0, libwayland-server0, libvulkan1"
fi

mkdir -p "$STAGE/DEBIAN"
cat > "$STAGE/DEBIAN/control" <<EOF
Package: $PKGNAME
Version: $PKGVER
Architecture: arm64
Maintainer: Kestrel <kestrel@localhost>
Depends: $DEPENDS
Section: graphics
Priority: optional
Description: Mesa for Kestrel: Turnip on KGSL, Zink and GBM
 Installed under $PREFIX beside the distribution's Mesa.
EOF
if [ "$FLAVOR" = compat ]; then
    # reproducible package: member timestamps must not carry the build time (the current flavor's
    # published package keeps its historical bytes, so this is compat-only)
    find "$STAGE" -exec touch -h -d @0 {} +
    export SOURCE_DATE_EPOCH=0
fi
dpkg-deb --root-owner-group --build "$STAGE" "$OUT/${PKGNAME}_${PKGVER}_arm64.deb"
echo "built $OUT/${PKGNAME}_${PKGVER}_arm64.deb"
