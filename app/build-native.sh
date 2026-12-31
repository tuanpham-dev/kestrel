#!/usr/bin/env bash
# Builds the app's native libraries and copies them into src/main/jniLibs/arm64-v8a:
#   libkestrel_run.so, libburrow.so  runtime/ (launcher and Burrow; executables named .so)
#   libkestrel_compositor.so         compositor/ (cargo ndk, release; libxkbcommon from tools/build-xkbcommon.sh)
#   libzstd_cli.so                   zstd 1.5.7 command line (image unpacking), built once in build/third_party
#   libkestrel_untar.so              static tar extractor run under Burrow by the installer
#   assets/catalog-keys/kestrel-1.pub, debug assets/catalog-keys/test.pub  from rootfs/keys
#   assets/image-signing.pub         from rootfs/keys
# The full edition (tools/edition.sh) also runs private/build-native.sh, which builds into the private folder.
set -euo pipefail
cd "$(dirname "$0")/.."
# physical paths: compilers record the real folder (getcwd) even when the checkout is reached through a symbolic link
R=$(pwd -P)
NDK=${ANDROID_NDK_HOME:-$HOME/Android/sdk/ndk/30.0.16248370}
OUT=app/src/main/jniLibs/arm64-v8a
# whatever is in jniLibs gets packaged: the libraries are collected in a staging folder and replace the whole set only
# once every one is built and checked, so a failed step leaves the last complete set (no partial or stale mix)
mkdir -p build
STAGE=$(mktemp -d build/jnilibs.XXXXXX)
trap 'rm -rf "$STAGE"' EXIT
rm -rf app/src/debug/jniLibs

make -s -C runtime all NDK="$NDK"
cp runtime/out/libkestrel_run.so runtime/out/libburrow.so runtime/out/libkestrel_untar.so "$STAGE/"
# the catalog public keys (the test key only in the debug source set, so a release APK cannot hold it)
rm -rf app/src/main/assets/catalog-keys app/src/debug/assets/catalog-keys   # only the keys of rootfs/keys, none left from before
install -D -m 644 rootfs/keys/catalog-signing.pub app/src/main/assets/catalog-keys/kestrel-1.pub
install -D -m 644 rootfs/keys/catalog-test.pub app/src/debug/assets/catalog-keys/test.pub
# the image-signing public key the installer verifies manifests with
install -D -m 644 rootfs/keys/image-signing.pub app/src/main/assets/image-signing.pub

# the compositor links a static libxkbcommon and Smithay with Kestrel's patches, both prepared in build/third_party.
# The remaps keep this tree's, cargo's and rustup's folders out of the library (paths are recorded as /kestrel, /cargo,
# /rustup); cargo's and rustup's homes are remapped both as given and as their physical paths. CARGO_ENCODED_RUSTFLAGS
# (flags separated by 0x1f) keeps a path with spaces whole.
tools/build-xkbcommon.sh
compositor/prepare-smithay.sh
# the third-party notices and the licences page's data must match the crates linked here (tools/gen-notices.py writes them)
tools/gen-notices.py --check
CH=${CARGO_HOME:-$HOME/.cargo}; RH=${RUSTUP_HOME:-$HOME/.rustup}
RF=(-L "$R/build/third_party/xkb-android-install/lib" "--remap-path-prefix=$R=/kestrel"
    "--remap-path-prefix=$CH=/cargo" "--remap-path-prefix=$(realpath -m "$CH")=/cargo"
    "--remap-path-prefix=$RH=/rustup" "--remap-path-prefix=$(realpath -m "$RH")=/rustup")
(cd compositor && CARGO_ENCODED_RUSTFLAGS=$(IFS=$'\x1f'; echo "${RF[*]}") ANDROID_NDK_HOME=$NDK cargo ndk -t arm64-v8a -P 31 build --release --locked -q)
cp compositor/target/aarch64-linux-android/release/libkestrel_compositor.so "$STAGE/"

# zstd 1.5.7, pinned to its commit (tools/clone-pinned.sh). It appends MOREFLAGS to its own flags (a CFLAGS would replace
# them); the map turns its assert paths relative. The stamp holds the commit, the flags and the NDK, so a binary built
# otherwise (or before the map) is rebuilt.
Z=build/third_party/zstd
ZCOMMIT=f8745da6ff1ad1e7bab384bd1f9d742439278e99
ZFLAGS="-ffile-prefix-map=$R=."
ZSTAMP="$ZCOMMIT $ZFLAGS $NDK"
tools/clone-pinned.sh "$Z" https://github.com/facebook/zstd.git v1.5.7 "$ZCOMMIT"
if [ ! -x "$Z/programs/zstd" ] || [ "$(cat "$Z/.kestrel-stamp" 2>/dev/null)" != "$ZSTAMP" ]; then
  T=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
  make -s -C "$Z" clean >/dev/null
  make -s -C "$Z/programs" -j8 CC="$T/aarch64-linux-android29-clang" AR="$T/llvm-ar" MOREFLAGS="$ZFLAGS" HAVE_THREAD=1 HAVE_ZLIB=0 HAVE_LZMA=0 HAVE_LZ4=0 zstd-release
  echo "$ZSTAMP" > "$Z/.kestrel-stamp"
fi
cp "$Z/programs/zstd" "$STAGE/libzstd_cli.so"

# the Venus render server (pinned virglrenderer + Kestrel patches, stamp-checked inside)
tools/build-virglrenderer.sh
cp runtime/out/venus/libkestrel_venus_server.so runtime/out/venus/libkestrel_venus_render.so "$STAGE/"
# the probe worker the app runs before a Venus start (identity enumeration, then the route test-allocation), one phase per process
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android31-clang" -O2 -Wall -fPIE -pie -ffile-prefix-map="$R=." \
  -o "$STAGE/libkestrel_venus_probe.so" runtime/venus/probe.c -ldl

# Every library must import only what Android 12 (API 31) has; the check also runs in every gradle build (checkNativeImports)
tools/check-native-imports.sh "$STAGE"
mkdir -p "$OUT"
rm -f "$OUT"/*.so
cp -p "$STAGE"/*.so "$OUT/"
ls -la "$OUT"

if [ "$(tools/edition.sh)" = full ]; then private/build-native.sh; fi
