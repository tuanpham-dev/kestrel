#!/usr/bin/env bash
# Builds guest/im/kestrel-im.c into runtime/out/kestrel-im with the host's arm64 cross compiler.
# Headers, libwayland-client and input-method-unstable-v1.xml come from the Debian packages of
# guest/sysroot.lock (tools/guest-sysroot.sh, no device needed); the protocol code is generated with the
# host's wayland-scanner. The binary links libwayland-client dynamically: each system's own copy (and its
# libffi) is used at run time.
# kestrel-session's build-deb.sh packages the result.
set -euo pipefail
cd "$(dirname "$0")/.."
tools/guest-sysroot.sh
R=build/guest-sysroot/root
XML=guest/im/input-method-unstable-v1.xml
[ -f "$XML" ] || XML=$R/usr/share/wayland-protocols/unstable/input-method/input-method-unstable-v1.xml
B=build/im
rm -rf "$B"; mkdir -p "$B" runtime/out
wayland-scanner client-header "$XML" "$B/input-method-unstable-v1-client-protocol.h"
wayland-scanner private-code "$XML" "$B/input-method-unstable-v1-protocol.c"
aarch64-linux-gnu-gcc -O2 -Wall -Werror -Wno-unused-parameter -ffile-prefix-map="$(pwd -P)"=. -I"$B" -I"$R/usr/include" \
    -o runtime/out/kestrel-im guest/im/kestrel-im.c "$B/input-method-unstable-v1-protocol.c" \
    -L"$R/usr/lib/aarch64-linux-gnu" -lwayland-client -Wl,--allow-shlib-undefined
echo "built runtime/out/kestrel-im"
