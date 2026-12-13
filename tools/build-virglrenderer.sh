#!/usr/bin/env bash
# Builds the Venus render server (virglrenderer, pinned in runtime/venus/pins.sh)
# with Kestrel's patch series (runtime/venus/patches/) for arm64-android, outputs:
#   runtime/out/venus/libkestrel_venus_server.so  (virgl_test_server)
#   runtime/out/venus/libkestrel_venus_render.so  (virgl_render_server worker)
# app/build-native.sh invokes this stamp-style: when the outputs exist and the
# stamp (pins + patches + this script + NDK + options) is unchanged it exits at
# once; any change rebuilds from a clean tree. Meson/ninja must be on PATH.
set -euo pipefail
cd "$(dirname "$0")/.."
R=$(pwd -P)

. runtime/venus/pins.sh

NDK=${ANDROID_NDK_HOME:-$HOME/Android/sdk/ndk/30.0.16248370}
OUT=$R/runtime/out/venus
CACHE=$OUT/cache
SRCROOT=$OUT/src
SRCDIR=$SRCROOT/virglrenderer-$VIRGL_REVISION
BUILD=$OUT/build
OPTS="-Dvenus=true -Dvrend=false -Dtests=false -Dtracing=none --buildtype=release -Ddefault_library=static"
STAMP="$VIRGL_REVISION $NDK $OPTS"
for f in runtime/venus/pins.sh tools/build-virglrenderer.sh runtime/venus/patches/*.patch; do
    STAMP="$STAMP $(sha256sum "$f" | cut -d' ' -f1)"
done

if [ -x "$OUT/libkestrel_venus_server.so" ] && [ -x "$OUT/libkestrel_venus_render.so" ] \
        && [ "$(cat "$OUT/.kestrel-stamp" 2>/dev/null)" = "$STAMP" ]; then
    exit 0
fi

mkdir -p "$CACHE" "$SRCROOT"
TARBALL=$CACHE/$VIRGL_TARBALL
rm -rf "$SRCDIR" "$BUILD"
if [ ! -f "$TARBALL" ]; then
    curl -fL --retry 3 -o "$TARBALL.part" "$VIRGL_TARBALL_URL" || true
    mv "$TARBALL.part" "$TARBALL" 2>/dev/null || true
fi
if echo "$VIRGL_TARBALL_SHA256  $TARBALL" | sha256sum -c - >/dev/null 2>&1; then
    tar xzf "$TARBALL" -C "$SRCROOT"
else
    # Archive unreachable or bot-walled: rev-verified clone fallback.
    echo "warning: archive tarball unavailable/unverified, cloning $VIRGL_GIT_URL" >&2
    rm -f "$TARBALL"
    git clone -q "$VIRGL_GIT_URL" "$SRCDIR"
    git -C "$SRCDIR" checkout -q "$VIRGL_REVISION"
    [ "$(git -C "$SRCDIR" rev-parse HEAD)" = "$VIRGL_REVISION" ] || {
        echo "clone HEAD != pin $VIRGL_REVISION" >&2; exit 1; }
    rm -rf "$SRCDIR/.git"
fi
for p in "$R"/runtime/venus/patches/*.patch; do
    [ -e "$p" ] || continue
    echo "applying $(basename "$p")"
    patch -d "$SRCDIR" -p1 --fuzz=0 --no-backup-if-mismatch < "$p"
done

TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
mkdir -p "$BUILD"
cat > "$BUILD/android-cross.txt" <<EOF
[binaries]
c = '$TC/bin/aarch64-linux-android34-clang'
cpp = '$TC/bin/aarch64-linux-android34-clang++'
ar = '$TC/bin/llvm-ar'
strip = '$TC/bin/llvm-strip'
pkg-config = 'pkg-config'

[properties]
sys_root = '$TC/sysroot'
needs_exe_wrapper = true

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
EOF

# venus-protocol codegen needs python3-mako on the host; bootstrap a
# venv in the output dir when the system python lacks it.
if ! python3 -c "import mako" 2>/dev/null; then
    if [ ! -x "$OUT/venv/bin/python3" ]; then
        python3 -m venv "$OUT/venv"
        "$OUT/venv/bin/pip" install -q mako
    fi
    export PATH="$OUT/venv/bin:$PATH"
fi

# Fixed build dir + prefix maps keep the outputs bit-reproducible across runs.
# Seal pkg-config: a host libdrm in the environment would define
# ENABLE_LIBDRM and then fail on the NDK sysroot's missing xf86drm.h.
export PKG_CONFIG_LIBDIR= PKG_CONFIG_PATH=

CFLAGS="-ffile-prefix-map=$SRCDIR=. -ffile-prefix-map=$BUILD=."
CXXFLAGS="$CFLAGS"
export CFLAGS CXXFLAGS
meson setup "$BUILD" "$SRCDIR" --cross-file "$BUILD/android-cross.txt" \
    -Dvenus=true -Dvrend=false -Dtests=false -Dtracing=none --buildtype=release \
    -Ddefault_library=static
ninja -C "$BUILD"

cp -L "$BUILD/vtest/virgl_test_server" "$OUT/libkestrel_venus_server.so"
cp -L "$BUILD/server/virgl_render_server" "$OUT/libkestrel_venus_render.so"
chmod 755 "$OUT/libkestrel_venus_server.so" "$OUT/libkestrel_venus_render.so"
echo "$STAMP" > "$OUT/.kestrel-stamp"
ls -la "$OUT"/*.so
