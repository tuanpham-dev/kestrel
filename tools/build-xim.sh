#!/usr/bin/env bash
# Builds guest/xim/kestrel-xim.c into runtime/out/kestrel-xim with the host's arm64 cross compiler.
# Headers and libraries (xcb-imdkit, xkbcommon-x11, xkbcommon, xcb-xkb, xcb) come from the Debian packages of
# guest/sysroot.lock (tools/guest-sysroot.sh, no device needed). The binary links them dynamically: each
# system's own copies are used at run time.
# kestrel-session's build-deb.sh packages the result.
set -euo pipefail
cd "$(dirname "$0")/.."
tools/guest-sysroot.sh
R=build/guest-sysroot/root
mkdir -p runtime/out
aarch64-linux-gnu-gcc -O2 -Wall -Werror -ffile-prefix-map="$(pwd -P)"=. -I"$R/usr/include" -o runtime/out/kestrel-xim guest/xim/kestrel-xim.c \
    -L"$R/usr/lib/aarch64-linux-gnu" -lxcb-imdkit -lxkbcommon-x11 -lxkbcommon -lxcb-xkb -lxcb -Wl,--allow-shlib-undefined
echo "built runtime/out/kestrel-xim"
