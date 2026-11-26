#!/usr/bin/env bash
# Builds libxkbcommon 1.13.2 as a static library for Android (arm64, API 31), which the compositor links
# (app/build-native.sh passes the folder through CARGO_ENCODED_RUSTFLAGS):
#   build/third_party/xkbcommon               the source at tag xkbcommon-1.13.2, pinned to its commit (tools/clone-pinned.sh)
#   build/third_party/xkb-android-install     include/ and lib/libxkbcommon.a, and .kestrel-stamp
# Exits at once when the library is installed and its stamp (commit, flags, NDK) is this build's. The prefix maps (this tree
# and the NDK, each as given and as its physical path) keep the debug line tables free of this computer's paths.
set -euo pipefail
cd "$(dirname "$0")/.."
R=$(pwd -P)
NDK=${ANDROID_NDK_HOME:-$HOME/Android/sdk/ndk/30.0.16248370}
NDKP=$(realpath -m "$NDK")
TAG=xkbcommon-1.13.2
COMMIT=d1442aaa6b635551182e83c3b55037f4c118c962
SRC=build/third_party/xkbcommon
INST=$R/build/third_party/xkb-android-install
CARGS="-ffile-prefix-map=$R=. -ffile-prefix-map=$NDK=/ndk"
[ "$NDKP" != "$NDK" ] && CARGS="$CARGS -ffile-prefix-map=$NDKP=/ndk"
STAMP="$COMMIT $CARGS"
[ -f "$INST/lib/libxkbcommon.a" ] && [ "$(cat "$INST/.kestrel-stamp" 2>/dev/null)" = "$STAMP" ] && exit 0

tools/clone-pinned.sh "$SRC" https://github.com/xkbcommon/libxkbcommon.git "$TAG" "$COMMIT"

T=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
CROSS=build/third_party/xkbcommon-android31.cross
cat > "$CROSS" <<EOF
[binaries]
c = '$T/aarch64-linux-android31-clang'
cpp = '$T/aarch64-linux-android31-clang++'
ar = '$T/llvm-ar'
strip = '$T/llvm-strip'
pkg-config = 'false'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8-a'
endian = 'little'
EOF

B=$SRC/build-android
rm -rf "$B" "$INST"
meson setup "$B" "$SRC" --cross-file="$CROSS" -Dprefix=/ -Ddefault_library=static \
  -Denable-x11=false -Denable-wayland=false -Denable-docs=false -Denable-tools=false -Denable-xkbregistry=false \
  -Denable-bash-completion=false -Dxkb-config-root=/system/usr/share/X11/xkb \
  "-Dc_args=$CARGS" >/dev/null
ninja -C "$B" >/dev/null
DESTDIR="$INST" meson install -C "$B" --no-rebuild >/dev/null
echo "$STAMP" > "$INST/.kestrel-stamp"
echo "libxkbcommon built at $INST"
