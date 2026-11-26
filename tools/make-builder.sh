#!/usr/bin/env bash
# Creates build/mesa-builder-arm64.tar.zst: an arm64 Debian 13 root with Mesa's build
# dependencies, used by mesa/build-in-root.sh. Needs mmdebstrap, qemu-user-static with
# binfmt, and unprivileged user namespaces.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/.." && pwd)
mkdir -p "$REPO/build"
PKGS=(
  ca-certificates curl xz-utils patch gcc g++ meson ninja-build pkg-config bison flex
  glslang-tools python3-mako python3-yaml python3-packaging
  libdrm-dev libexpat1-dev zlib1g-dev libzstd-dev libelf-dev libglvnd-dev
  libx11-dev libx11-xcb-dev libxext-dev libxfixes-dev libxrandr-dev libxxf86vm-dev libxshmfence-dev
  libxcb1-dev libxcb-dri3-dev libxcb-present-dev libxcb-randr0-dev libxcb-shm0-dev libxcb-sync-dev
  libxcb-xfixes0-dev libxcb-glx0-dev libwayland-dev libwayland-egl-backend-dev wayland-protocols
  libva-dev dpkg-dev vulkan-tools mesa-utils
)
mmdebstrap --mode=unshare --arch=arm64 --variant=apt --include="$(IFS=,; echo "${PKGS[*]}")" \
  trixie "$REPO/build/mesa-builder-arm64.tar.zst" http://deb.debian.org/debian
