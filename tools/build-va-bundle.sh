#!/usr/bin/env bash
# Builds guest/va-driver/kestrel_drv_video.c (Kestrel's VA-API driver) into
# runtime/out/bundle/kestrel_drv_video.so with the host's arm64 cross compiler, for the tools
# bundle (tools/build-guest-tools.sh installs it as lib/dri/kestrel_drv_video.so, where Flatpak
# apps find it; the systems' own copy comes from tools/build-va.sh, built on-device).
# libva's headers come from the pinned guest/sysroot.lock package (tools/guest-sysroot.sh);
# only the headers are pinned — glibc and the kernel headers (<linux/dma-buf.h>) come from the
# PC's cross toolchain, as for tools/build-im.sh. The driver needs no library but libc and must
# load on glibc 2.35 (tools/build-guest-tools.sh checks); callers link nothing.
set -euo pipefail
cd "$(dirname "$0")/.."
tools/guest-sysroot.sh
R=build/guest-sysroot/root
mkdir -p runtime/out/bundle
aarch64-linux-gnu-gcc -O2 -Wall -Wextra -Werror -fPIC -shared -fvisibility=hidden \
    -ffile-prefix-map="$(pwd -P)"=. -I"$R/usr/include" \
    -o runtime/out/bundle/kestrel_drv_video.so guest/va-driver/kestrel_drv_video.c -lpthread
echo "built runtime/out/bundle/kestrel_drv_video.so"
