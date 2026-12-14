#!/usr/bin/env bash
# Builds the Venus render server (virglrenderer, pinned in runtime/venus/pins.sh)
# with Kestrel's patch series (runtime/venus/patches/) for arm64-android, outputs:
#   runtime/out/venus/libkestrel_venus_server.so  (virgl_test_server)
#   runtime/out/venus/libkestrel_venus_render.so  (virgl_render_server worker)
# app/build-native.sh invokes this stamp-style: when the outputs exist and the
# stamp (pins + patches + this script + NDK + options + toolchain versions) is
# unchanged it exits at once; any change rebuilds from a clean tree.
# Meson/ninja must be on PATH. Context workers run as threads inside the
# per-session render server process (-Drender-server-worker=thread; the
# proxy still execs the render binary per session) so the device-memory
# caps accounting binds across contexts in that process.
# (-Drender-server-mode=thread would also work for caps but builds no
# virgl_render_server executable to stage.)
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
OPTS="-Dvenus=true -Dvrend=false -Dtests=false -Dtracing=none --buildtype=release -Ddefault_library=static -Drender-server-mode=process -Drender-server-worker=thread"
# Pinned host python packages for venus-protocol codegen (mako wheel is
# pure-python, hash-stable across interpreters; markupsafe is version-pinned).
MAKO_VERSION=1.4.3
MAKO_WHEEL_SHA256=723296007c870bfd6b3f0c3230dba7198096e5269297ebf5e4eff9e7ffa39d4f
MARKUPSAFE_VERSION=3.0.4
# cp313 manylinux wheel (the interpreter this venv is created with).
MARKUPSAFE_WHEEL=markupsafe-3.0.4-cp313-cp313-manylinux2014_x86_64.manylinux_2_17_x86_64.manylinux_2_28_x86_64.whl
MARKUPSAFE_WHEEL_SHA256=434139499bb20b502ed3baa1f169e618f924a97e7a777fea1a49446d80106cf6

# venus-protocol codegen needs python3-mako on the host; bootstrap a
# venv in the output dir when the system python lacks it. The venv is
# built aside and moved into place only once both pinned wheels verified
# and installed, so a failed run never leaves a half venv that later
# runs would take as ready.
if ! python3 -c "import mako" 2>/dev/null; then
    if ! "$OUT/venv/bin/python3" -c "import mako" 2>/dev/null; then
        PYTAG=$(python3 -c 'import sys; print("cp%d%d" % sys.version_info[:2])')
        [ "$PYTAG" = cp313 ] || {
            echo "build-virglrenderer: the pinned markupsafe wheel is for cp313, python3 is $PYTAG; install python3-mako instead" >&2; exit 1; }
        rm -rf "$OUT/venv" "$OUT/venv.new"
        mkdir -p "$OUT"
        python3 -m venv "$OUT/venv.new"
        WHEELS=$OUT/venv.new/wheels
        mkdir -p "$WHEELS"
        "$OUT/venv.new/bin/pip" download -q --no-cache-dir --no-deps \
            -d "$WHEELS" "mako==$MAKO_VERSION" "markupsafe==$MARKUPSAFE_VERSION"
        echo "$MAKO_WHEEL_SHA256  $WHEELS/mako-$MAKO_VERSION-py3-none-any.whl" \
            | sha256sum -c -
        echo "$MARKUPSAFE_WHEEL_SHA256  $WHEELS/$MARKUPSAFE_WHEEL" \
            | sha256sum -c -
        "$OUT/venv.new/bin/pip" install -q --no-cache-dir --no-index \
            --find-links "$WHEELS" \
            "mako==$MAKO_VERSION" "markupsafe==$MARKUPSAFE_VERSION"
        # only bin/python3 and site-packages are used after this (the pip
        # script's absolute shebang would be stale, and is not used)
        mv "$OUT/venv.new" "$OUT/venv"
        "$OUT/venv/bin/python3" -c "import mako"
    fi
    export PATH="$OUT/venv/bin:$PATH"
fi
MAKO_VER=$(python3 -c "import mako; print(mako.__version__)" 2>/dev/null || echo unknown)
MESON_VER=$(meson --version)
NINJA_VER=$(ninja --version)

STAMP="$VIRGL_REVISION $NDK $OPTS meson=$MESON_VER ninja=$NINJA_VER mako=$MAKO_VER"
for f in runtime/venus/pins.sh tools/build-virglrenderer.sh runtime/venus/patches/*.patch; do
    STAMP="$STAMP $(sha256sum "$f" | cut -d' ' -f1)"
done

# The stamp records which fetch path the last build used; a mode change
# alone does not invalidate outputs (same pinned tree either way).
PREV_FETCH=$(sed -n 's/.*fetch=\([a-z]*\).*/\1/p' "$OUT/.kestrel-stamp" 2>/dev/null || true)
if [ -n "$PREV_FETCH" ] && [ -x "$OUT/libkestrel_venus_server.so" ] \
        && [ -x "$OUT/libkestrel_venus_render.so" ] \
        && [ "$(cat "$OUT/.kestrel-stamp" 2>/dev/null)" = "$STAMP fetch=$PREV_FETCH" ]; then
    exit 0
fi

mkdir -p "$CACHE" "$SRCROOT"
TARBALL=$CACHE/$VIRGL_TARBALL
rm -rf "$SRCDIR" "$BUILD"
FETCH_MODE=
if [ ! -f "$TARBALL" ]; then
    curl -fL --retry 3 -o "$TARBALL.part" "$VIRGL_TARBALL_URL" || true
    mv "$TARBALL.part" "$TARBALL" 2>/dev/null || true
fi
if echo "$VIRGL_TARBALL_SHA256  $TARBALL" | sha256sum -c - >/dev/null 2>&1; then
    tar xzf "$TARBALL" -C "$SRCROOT"
    FETCH_MODE=tarball
else
    # Archive unreachable or bot-walled: rev-verified clone fallback.
    echo "warning: archive tarball unavailable/unverified, cloning $VIRGL_GIT_URL" >&2
    rm -f "$TARBALL"
    git clone -q "$VIRGL_GIT_URL" "$SRCDIR"
    git -C "$SRCDIR" checkout -q "$VIRGL_REVISION"
    [ "$(git -C "$SRCDIR" rev-parse HEAD)" = "$VIRGL_REVISION" ] || {
        echo "clone HEAD != pin $VIRGL_REVISION" >&2; exit 1; }
    rm -rf "$SRCDIR/.git"
    FETCH_MODE=clone
fi
echo "virglrenderer fetched via $FETCH_MODE"
for p in "$R"/runtime/venus/patches/*.patch; do
    [ -e "$p" ] || continue
    echo "applying $(basename "$p")"
    patch -d "$SRCDIR" -p1 --fuzz=0 --no-backup-if-mismatch < "$p"
done

TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
mkdir -p "$BUILD"
cat > "$BUILD/android-cross.txt" <<EOF
[binaries]
c = '$TC/bin/aarch64-linux-android31-clang'
cpp = '$TC/bin/aarch64-linux-android31-clang++'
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

# Seal pkg-config: a host libdrm in the environment would define
# ENABLE_LIBDRM and then fail on the NDK sysroot's missing xf86drm.h.
export PKG_CONFIG_LIBDIR= PKG_CONFIG_PATH=

# Fixed build dir + prefix maps keep the outputs bit-reproducible across runs.
CFLAGS="-ffile-prefix-map=$SRCDIR=. -ffile-prefix-map=$BUILD=."
CXXFLAGS="$CFLAGS"
export CFLAGS CXXFLAGS
# shellcheck disable=SC2086 # OPTS is the one option list (also in the stamp)
meson setup "$BUILD" "$SRCDIR" --cross-file "$BUILD/android-cross.txt" $OPTS
ninja -C "$BUILD"

cp -L "$BUILD/vtest/virgl_test_server" "$OUT/libkestrel_venus_server.so"
cp -L "$BUILD/server/virgl_render_server" "$OUT/libkestrel_venus_render.so"
chmod 755 "$OUT/libkestrel_venus_server.so" "$OUT/libkestrel_venus_render.so"
echo "$STAMP fetch=$FETCH_MODE" > "$OUT/.kestrel-stamp"
ls -la "$OUT"/*.so
